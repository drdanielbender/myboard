/*
 * Copyright (C) 2026 Myboard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package de.teamknowledge.myboard.llm

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Abstraction over the isolated `:ml` transformer backend so `MyboardTransformerSuggestionProvider`
 * can be unit-tested on JVM without Android Binder.
 */
interface MyboardLlmBackend {
    val statusFlow: StateFlow<MlServiceStatus>
    val modelInfoFlow: StateFlow<ModelMetadata>

    fun isReady(): Boolean

    suspend fun ensureModelLoaded(
        modelPath: String,
        nCtx: Int = MyboardLlmEngine.DEFAULT_CTX,
        nThreads: Int = MyboardLlmEngine.DEFAULT_THREADS,
        useMmap: Boolean = true,
    ): Boolean

    fun triggerLazyWarmup(
        modelPath: String,
        nCtx: Int = MyboardLlmEngine.DEFAULT_CTX,
        nThreads: Int = MyboardLlmEngine.DEFAULT_THREADS,
    ) {}

    suspend fun refreshStatus() {}

    suspend fun predictNextWords(
        contextUtf8: String,
        maxWords: Int = 5,
        maxSubwordsPerWord: Int = 2,
    ): List<NextWordPrediction>

    suspend fun predictPrefixWords(
        contextBeforeWordUtf8: String,
        prefixUtf8: String,
        maxWords: Int = 5,
        maxSubwordsPerWord: Int = 2,
    ): List<NextWordPrediction>

    suspend fun scoreCandidates(
        contextBeforeWordUtf8: String,
        candidates: List<String>,
    ): FloatArray?

    fun clearKvCache()

    fun notifyIdle(unloadDelayMs: Long)

    fun cancelIdleUnload()

    fun unloadModel()
}

/**
 * Auto-rebinding, timeout-bounded IPC client for [MyboardMlService] (`:ml` process).
 *
 * Never blocks or crashes the main IME process:
 * - Hard [ipcTimeoutMs] (default 600 ms) timeout on all inference calls
 * - Transparently rebinds if `:ml` is killed by Android LMK
 * - Receives unload callbacks from `:ml` (idle timeout, `onTrimMemory`, `onLowMemory`) so client
 *   readiness never goes stale
 * - Runs model loads on an internal scope so cancelling a debounced caller never aborts an
 *   in-flight bind or GGUF load
 * - Returns empty/null on timeout, unload, or IPC error so dictionary fallback is seamless
 */
class MyboardLlmClient(
    context: Context,
    private val ipcTimeoutMs: Long = DEFAULT_IPC_TIMEOUT_MS,
) : MyboardLlmBackend {
    private data class LoadSpec(
        val modelPath: String,
        val nCtx: Int,
        val nThreads: Int,
        val useMmap: Boolean,
    )

    private sealed interface IpcCallResult<out T> {
        data class Value<T>(val value: T) : IpcCallResult<T>
        data object ModelUnloaded : IpcCallResult<Nothing>
        data object Failed : IpcCallResult<Nothing>
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val loadMutex = Mutex()
    private val bindLock = Any()

    @Volatile
    private var service: IMyboardLlmService? = null
    @Volatile
    private var isBound = false
    @Volatile
    private var activeModelPath: String? = null
    @Volatile
    private var activeThreads: Int = MyboardLlmEngine.DEFAULT_THREADS
    @Volatile
    private var activeCtx: Int = MyboardLlmEngine.DEFAULT_CTX
    private var pendingConnect: CompletableDeferred<IMyboardLlmService?>? = null
    private var inFlightLoad: Pair<LoadSpec, Deferred<Boolean>>? = null

    private val _statusFlow = MutableStateFlow(MlServiceStatus.DISCONNECTED)
    override val statusFlow: StateFlow<MlServiceStatus> = _statusFlow.asStateFlow()

    private val _modelInfoFlow = MutableStateFlow(ModelMetadata.Unloaded)
    override val modelInfoFlow: StateFlow<ModelMetadata> = _modelInfoFlow.asStateFlow()

    private val serviceCallback = object : IMyboardLlmCallback.Stub() {
        override fun onModelUnloaded() {
            Log.i(TAG, ":ml notified model unloaded (idle/memory trim); syncing client status")
            syncUnloadedStatusAsync()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = IMyboardLlmService.Stub.asInterface(binder)
            synchronized(bindLock) {
                service = svc
                isBound = true
                pendingConnect?.complete(svc)
                pendingConnect = null
            }
            scope.launch {
                loadMutex.withLock {
                    if (service !== svc) return@withLock
                    try {
                        svc.registerCallback(serviceCallback)
                        refreshStatusFromServiceLocked(svc)
                    } catch (e: RemoteException) {
                        handleRemoteException(e)
                    }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, ":ml service disconnected (likely killed by LMK); will lazily rebind")
            handleDisconnect()
        }

        override fun onBindingDied(name: ComponentName?) {
            Log.w(TAG, ":ml service binding died; resetting connection")
            handleDisconnect()
        }
    }

    private fun handleDisconnect() {
        synchronized(bindLock) {
            service = null
            isBound = false
            activeModelPath = null
            pendingConnect?.complete(null)
            pendingConnect = null
        }
        _statusFlow.value = MlServiceStatus.DISCONNECTED
        _modelInfoFlow.value = ModelMetadata.Unloaded
    }

    private fun markLocallyUnloadedIfReady() {
        if (_statusFlow.compareAndSet(MlServiceStatus.READY, MlServiceStatus.IDLE_UNLOADED)) {
            activeModelPath = null
            _modelInfoFlow.value = ModelMetadata.Unloaded
        }
    }

    private fun syncUnloadedStatusAsync() {
        scope.launch {
            loadMutex.withLock {
                val svc = service ?: return@withLock
                try {
                    if (!svc.isModelLoaded) {
                        activeModelPath = null
                        _modelInfoFlow.value = ModelMetadata.Unloaded
                        _statusFlow.value = MlServiceStatus.IDLE_UNLOADED
                    }
                } catch (e: RemoteException) {
                    handleRemoteException(e)
                }
            }
        }
    }

    private fun refreshStatusFromServiceLocked(svc: IMyboardLlmService) {
        val loaded = svc.isModelLoaded
        if (loaded) {
            val meta = ModelMetadata.parse(svc.modelInfo)
            _modelInfoFlow.value = meta
            _statusFlow.value = MlServiceStatus.READY
        } else {
            activeModelPath = null
            _modelInfoFlow.value = ModelMetadata.Unloaded
            _statusFlow.value = MlServiceStatus.IDLE_UNLOADED
        }
    }

    override suspend fun refreshStatus() {
        withContext(Dispatchers.IO) {
            loadMutex.withLock {
                val svc = service ?: return@withLock
                try {
                    refreshStatusFromServiceLocked(svc)
                } catch (e: RemoteException) {
                    handleRemoteException(e)
                }
            }
        }
    }

    private suspend fun ensureBound(): IMyboardLlmService? {
        service?.let { return it }
        val deferred = synchronized(bindLock) {
            service?.let { return it }
            val existing = pendingConnect
            if (existing != null) {
                existing
            } else {
                _statusFlow.value = MlServiceStatus.CONNECTING
                val created = CompletableDeferred<IMyboardLlmService?>()
                pendingConnect = created
                val intent = Intent(appContext, MyboardMlService::class.java)
                val bound = try {
                    appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                } catch (t: Throwable) {
                    Log.e(TAG, "bindService failed", t)
                    false
                }
                if (!bound) {
                    pendingConnect = null
                    _statusFlow.value = MlServiceStatus.ERROR
                    created.complete(null)
                }
                created
            }
        }
        return withTimeoutOrNull(BIND_TIMEOUT_MS) { deferred.await() }
    }

    override fun isReady(): Boolean {
        return service != null && _statusFlow.value == MlServiceStatus.READY
    }

    override suspend fun ensureModelLoaded(
        modelPath: String,
        nCtx: Int,
        nThreads: Int,
        useMmap: Boolean,
    ): Boolean {
        if (modelPath.isBlank()) return false
        val spec = LoadSpec(modelPath, nCtx, nThreads, useMmap)
        val deferred = synchronized(bindLock) {
            val existing = inFlightLoad
            if (existing != null && existing.first == spec && existing.second.isActive) {
                existing.second
            } else {
                val created = scope.async {
                    ensureModelLoadedInternal(modelPath, nCtx, nThreads, useMmap)
                }
                inFlightLoad = spec to created
                created.invokeOnCompletion {
                    synchronized(bindLock) {
                        if (inFlightLoad?.second === created) {
                            inFlightLoad = null
                        }
                    }
                }
                created
            }
        }
        return deferred.await()
    }

    private suspend fun ensureModelLoadedInternal(
        modelPath: String,
        nCtx: Int,
        nThreads: Int,
        useMmap: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        loadMutex.withLock {
            val svc = ensureBound() ?: return@withContext false
            try {
                svc.registerCallback(serviceCallback)
                if (svc.isModelLoaded &&
                    activeModelPath == modelPath &&
                    activeCtx == nCtx &&
                    activeThreads == nThreads
                ) {
                    svc.cancelIdleUnload()
                    if (_statusFlow.value != MlServiceStatus.READY) {
                        _modelInfoFlow.value = ModelMetadata.parse(svc.modelInfo)
                        _statusFlow.value = MlServiceStatus.READY
                    }
                    return@withContext true
                }
                _statusFlow.value = MlServiceStatus.LOADING
                val ok = svc.loadModel(modelPath, nCtx, nThreads, useMmap)
                if (ok) {
                    activeModelPath = modelPath
                    activeCtx = nCtx
                    activeThreads = nThreads
                    _modelInfoFlow.value = ModelMetadata.parse(svc.modelInfo)
                    _statusFlow.value = MlServiceStatus.READY
                } else {
                    activeModelPath = null
                    _modelInfoFlow.value = ModelMetadata.Unloaded
                    _statusFlow.value = MlServiceStatus.ERROR
                }
                ok
            } catch (e: RemoteException) {
                handleRemoteException(e)
                false
            }
        }
    }

    override suspend fun predictNextWords(
        contextUtf8: String,
        maxWords: Int,
        maxSubwordsPerWord: Int,
    ): List<NextWordPrediction> {
        val svc = service ?: return emptyList()
        if (_statusFlow.value != MlServiceStatus.READY) return emptyList()
        val result = withTimeoutOrNull(ipcTimeoutMs) {
            withContext(Dispatchers.IO) {
                try {
                    val raw = svc.predictNextWords(contextUtf8, maxWords, maxSubwordsPerWord)
                    if (raw == null) {
                        IpcCallResult.ModelUnloaded
                    } else {
                        IpcCallResult.Value(raw.mapNotNull { NextWordPrediction.parse(it) })
                    }
                } catch (e: RemoteException) {
                    handleRemoteException(e)
                    IpcCallResult.Failed
                }
            }
        }
        return when (result) {
            is IpcCallResult.Value -> result.value
            IpcCallResult.ModelUnloaded -> {
                markLocallyUnloadedIfReady()
                syncUnloadedStatusAsync()
                emptyList()
            }
            IpcCallResult.Failed, null -> emptyList()
        }
    }

    override suspend fun predictPrefixWords(
        contextBeforeWordUtf8: String,
        prefixUtf8: String,
        maxWords: Int,
        maxSubwordsPerWord: Int,
    ): List<NextWordPrediction> {
        if (prefixUtf8.isEmpty()) return emptyList()
        val svc = service ?: return emptyList()
        if (_statusFlow.value != MlServiceStatus.READY) return emptyList()
        val result = withTimeoutOrNull(ipcTimeoutMs) {
            withContext(Dispatchers.IO) {
                try {
                    val raw = svc.predictPrefixWords(contextBeforeWordUtf8, prefixUtf8, maxWords, maxSubwordsPerWord)
                    if (raw == null) {
                        IpcCallResult.ModelUnloaded
                    } else {
                        IpcCallResult.Value(raw.mapNotNull { NextWordPrediction.parse(it) })
                    }
                } catch (e: RemoteException) {
                    handleRemoteException(e)
                    IpcCallResult.Failed
                }
            }
        }
        return when (result) {
            is IpcCallResult.Value -> result.value
            IpcCallResult.ModelUnloaded -> {
                markLocallyUnloadedIfReady()
                syncUnloadedStatusAsync()
                emptyList()
            }
            IpcCallResult.Failed, null -> emptyList()
        }
    }

    override suspend fun scoreCandidates(
        contextBeforeWordUtf8: String,
        candidates: List<String>,
    ): FloatArray? {
        if (candidates.isEmpty()) return FloatArray(0)
        val svc = service ?: return null
        if (_statusFlow.value != MlServiceStatus.READY) return null
        val result = withTimeoutOrNull(ipcTimeoutMs) {
            withContext(Dispatchers.IO) {
                try {
                    val raw = svc.scoreCandidates(contextBeforeWordUtf8, candidates.toTypedArray())
                    if (raw == null) {
                        IpcCallResult.ModelUnloaded
                    } else {
                        IpcCallResult.Value(raw)
                    }
                } catch (e: RemoteException) {
                    handleRemoteException(e)
                    IpcCallResult.Failed
                }
            }
        }
        return when (result) {
            is IpcCallResult.Value -> result.value
            IpcCallResult.ModelUnloaded -> {
                markLocallyUnloadedIfReady()
                syncUnloadedStatusAsync()
                null
            }
            IpcCallResult.Failed, null -> null
        }
    }

    override fun clearKvCache() {
        val svc = service ?: return
        scope.launch {
            try {
                svc.clearKvCache()
            } catch (e: RemoteException) {
                handleRemoteException(e)
            }
        }
    }

    override fun notifyIdle(unloadDelayMs: Long) {
        val svc = service ?: return
        scope.launch {
            try {
                svc.notifyIdle(unloadDelayMs)
            } catch (e: RemoteException) {
                handleRemoteException(e)
            }
        }
    }

    override fun cancelIdleUnload() {
        val svc = service ?: return
        scope.launch {
            try {
                svc.cancelIdleUnload()
            } catch (e: RemoteException) {
                handleRemoteException(e)
            }
        }
    }

    override fun unloadModel() {
        scope.launch {
            loadMutex.withLock {
                val svc = service ?: return@withLock
                try {
                    svc.unloadModel()
                    activeModelPath = null
                    _modelInfoFlow.value = ModelMetadata.Unloaded
                    _statusFlow.value = MlServiceStatus.IDLE_UNLOADED
                } catch (e: RemoteException) {
                    handleRemoteException(e)
                }
            }
        }
    }

    override fun triggerLazyWarmup(
        modelPath: String,
        nCtx: Int,
        nThreads: Int,
    ) {
        if (modelPath.isBlank()) return
        scope.launch {
            ensureModelLoaded(modelPath, nCtx, nThreads, useMmap = true)
        }
    }

    private fun handleRemoteException(e: RemoteException) {
        if (e is DeadObjectException) {
            Log.w(TAG, ":ml process died during IPC; resetting client state")
            handleDisconnect()
        } else {
            Log.w(TAG, "IPC call to :ml failed", e)
        }
    }

    companion object {
        private const val TAG = "MyboardLlmClient"
        const val DEFAULT_IPC_TIMEOUT_MS = 600L
        private const val BIND_TIMEOUT_MS = 1_500L
    }
}
