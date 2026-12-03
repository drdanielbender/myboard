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

package de.teamknowledge.myboard.asr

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
 * Events delivered from the `:ml` ASR service back to the voice controller.
 */
interface MyboardAsrEventListener {
    fun onPartialResult(text: String) {}
    fun onUtteranceResult(text: String, startSample: Long, sampleCount: Long)
    fun onSessionFinished() {}
    fun onSpeechStateChanged(speechDetected: Boolean) {}
    fun onError(message: String)
    fun onServiceDisconnected() {}
}

/**
 * Abstraction over the isolated `:ml` ASR service so `MyboardVoiceController` and
 * `MyboardMlResidencyCoordinator` can be unit-tested on JVM without Android Binder.
 */
interface MyboardAsrBackend {
    val statusFlow: StateFlow<AsrServiceStatus>
    val modelInfoFlow: StateFlow<AsrModelMetadata>
    val lastError: String? get() = null

    fun isReady(): Boolean

    fun setEventListener(listener: MyboardAsrEventListener?)

    suspend fun ensureModelLoaded(
        bundleDir: String,
        numThreads: Int = MyboardAsrEngine.DEFAULT_THREADS,
        vadThreshold: Float = MyboardAsrEngine.DEFAULT_VAD_THRESHOLD,
        vadMinSilenceSec: Float = MyboardAsrEngine.DEFAULT_VAD_MIN_SILENCE_SEC,
        vadMaxSpeechSec: Float = MyboardAsrEngine.DEFAULT_VAD_MAX_SPEECH_SEC,
        languageHint: String = "",
    ): Boolean

    suspend fun refreshStatus() {}

    suspend fun startSession(clearPrevious: Boolean = true): Boolean

    fun acceptAudioPcm16(samples: ShortArray): Boolean

    fun finishSession()

    fun cancelSession()

    fun notifyIdle(unloadDelayMs: Long)

    fun cancelIdleUnload()

    fun unloadModel()
}

/**
 * Auto-rebinding IPC client for [MyboardAsrService] (`:ml` process).
 */
class MyboardAsrClient(
    context: Context,
    private val diagnosticObserver: ((level: Char, tag: String, message: String) -> Unit)? = null,
) : MyboardAsrBackend {
    private data class LoadSpec(
        val bundleDir: String,
        val numThreads: Int,
        val vadThreshold: Float,
        val vadMinSilenceSec: Float,
        val vadMaxSpeechSec: Float,
        val languageHint: String,
    )

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val loadMutex = Mutex()
    private val bindLock = Any()

    @Volatile
    private var service: IMyboardAsrService? = null

    @Volatile
    private var isBound = false

    @Volatile
    private var activeLoadSpec: LoadSpec? = null

    @Volatile
    private var eventListener: MyboardAsrEventListener? = null

    private var pendingConnect: CompletableDeferred<IMyboardAsrService?>? = null
    private var inFlightLoad: Pair<LoadSpec, Deferred<Boolean>>? = null

    private val _statusFlow = MutableStateFlow(AsrServiceStatus.DISCONNECTED)
    override val statusFlow: StateFlow<AsrServiceStatus> = _statusFlow.asStateFlow()

    private val _modelInfoFlow = MutableStateFlow(AsrModelMetadata.Unloaded)
    override val modelInfoFlow: StateFlow<AsrModelMetadata> = _modelInfoFlow.asStateFlow()

    @Volatile
    private var _lastError: String? = null
    override val lastError: String?
        get() = _lastError

    private fun diag(level: Char, tag: String, message: String) {
        runCatching { diagnosticObserver?.invoke(level, tag, message) }
    }

    private val serviceCallback = object : IMyboardAsrCallback.Stub() {
        override fun onPartialResult(text: String?) {
            if (!text.isNullOrEmpty()) {
                eventListener?.onPartialResult(text)
            }
        }

        override fun onUtteranceResult(text: String?, startSample: Long, sampleCount: Long) {
            if (!text.isNullOrBlank()) {
                eventListener?.onUtteranceResult(text, startSample, sampleCount)
            }
        }

        override fun onSessionFinished() {
            eventListener?.onSessionFinished()
        }

        override fun onSpeechStateChanged(speechDetected: Boolean) {
            eventListener?.onSpeechStateChanged(speechDetected)
        }

        override fun onError(message: String?) {
            eventListener?.onError(message ?: "ASR error")
        }

        override fun onModelUnloaded() {
            Log.i(TAG, ":ml notified ASR model unloaded (idle/memory trim); syncing status")
            diag('I', "IPC", ":ml notified ASR model unloaded")
            syncUnloadedStatusAsync()
        }

        override fun onDiagnosticEvent(level: String?, tag: String?, message: String?) {
            val msg = message?.takeIf { it.isNotBlank() } ?: return
            val levelChar = level?.firstOrNull() ?: 'I'
            val cleanTag = tag?.takeIf { it.isNotBlank() } ?: "ASR"
            diag(levelChar, cleanTag, msg)
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = IMyboardAsrService.Stub.asInterface(binder)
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
            Log.w(TAG, ":ml ASR service disconnected (likely killed by LMK)")
            _lastError = "ML voice service disconnected"
            diag('E', "IPC", ":ml ASR service disconnected (likely LMK)")
            handleDisconnect()
        }

        override fun onBindingDied(name: ComponentName?) {
            Log.w(TAG, ":ml ASR service binding died; resetting")
            _lastError = "ML voice service binding died"
            diag('E', "IPC", ":ml ASR service binding died")
            handleDisconnect()
        }
    }

    override fun setEventListener(listener: MyboardAsrEventListener?) {
        eventListener = listener
    }

    override fun isReady(): Boolean = service != null && _statusFlow.value == AsrServiceStatus.READY

    private fun handleDisconnect() {
        synchronized(bindLock) {
            service = null
            isBound = false
            activeLoadSpec = null
            pendingConnect?.complete(null)
            pendingConnect = null
        }
        _statusFlow.value = AsrServiceStatus.DISCONNECTED
        _modelInfoFlow.value = AsrModelMetadata.Unloaded
        eventListener?.onServiceDisconnected()
    }

    private fun syncUnloadedStatusAsync() {
        scope.launch {
            loadMutex.withLock {
                val svc = service ?: return@withLock
                try {
                    if (!svc.isModelLoaded) {
                        activeLoadSpec = null
                        _modelInfoFlow.value = AsrModelMetadata.Unloaded
                        _statusFlow.value = AsrServiceStatus.IDLE_UNLOADED
                    }
                } catch (e: RemoteException) {
                    handleRemoteException(e)
                }
            }
        }
    }

    private fun refreshStatusFromServiceLocked(svc: IMyboardAsrService) {
        val loaded = svc.isModelLoaded
        if (loaded) {
            _modelInfoFlow.value = AsrModelMetadata.parse(svc.modelInfo)
            _statusFlow.value = AsrServiceStatus.READY
        } else {
            activeLoadSpec = null
            _modelInfoFlow.value = AsrModelMetadata.Unloaded
            _statusFlow.value = AsrServiceStatus.IDLE_UNLOADED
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

    private suspend fun ensureBound(): IMyboardAsrService? {
        service?.let { return it }
        val deferred = synchronized(bindLock) {
            service?.let { return it }
            val existing = pendingConnect
            if (existing != null) {
                existing
            } else {
                _statusFlow.value = AsrServiceStatus.CONNECTING
                val created = CompletableDeferred<IMyboardAsrService?>()
                pendingConnect = created
                val intent = Intent(appContext, MyboardAsrService::class.java)
                val bound = try {
                    appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
                } catch (e: SecurityException) {
                    Log.e(TAG, "Failed to bind MyboardAsrService", e)
                    _lastError = "Cannot bind ASR service"
                    diag('E', "IPC", "bindService SecurityException: ${e.message}")
                    false
                }
                if (!bound) {
                    pendingConnect = null
                    _statusFlow.value = AsrServiceStatus.ERROR
                    if (_lastError == null) {
                        _lastError = "Failed to start ML voice service"
                        diag('E', "IPC", "bindService returned false")
                    }
                    created.complete(null)
                }
                created
            }
        }
        val connected = withTimeoutOrNull(BIND_TIMEOUT_MS) { deferred.await() }
        if (connected == null && _lastError == null) {
            _lastError = "ML voice service bind timed out"
            diag('E', "IPC", "bindService timed out after ${BIND_TIMEOUT_MS}ms")
        }
        return connected
    }

    override suspend fun ensureModelLoaded(
        bundleDir: String,
        numThreads: Int,
        vadThreshold: Float,
        vadMinSilenceSec: Float,
        vadMaxSpeechSec: Float,
        languageHint: String,
    ): Boolean {
        val spec = LoadSpec(
            bundleDir = bundleDir,
            numThreads = numThreads,
            vadThreshold = vadThreshold,
            vadMinSilenceSec = vadMinSilenceSec,
            vadMaxSpeechSec = vadMaxSpeechSec,
            languageHint = languageHint,
        )
        val existingDeferred = synchronized(bindLock) {
            val current = inFlightLoad
            if (current != null && current.first == spec && current.second.isActive) {
                current.second
            } else {
                val launched = scope.async { loadModelInternal(spec) }
                inFlightLoad = spec to launched
                launched
            }
        }
        return existingDeferred.await()
    }

    private suspend fun loadModelInternal(spec: LoadSpec): Boolean {
        return loadMutex.withLock {
            _lastError = null
            val svc = ensureBound() ?: return@withLock false
            try {
                if (activeLoadSpec == spec && svc.isModelLoaded) {
                    _statusFlow.value = AsrServiceStatus.READY
                    return@withLock true
                }
                _statusFlow.value = AsrServiceStatus.LOADING
                svc.registerCallback(serviceCallback)
                val ok = svc.loadModel(
                    spec.bundleDir,
                    spec.numThreads,
                    spec.vadThreshold,
                    spec.vadMinSilenceSec,
                    spec.vadMaxSpeechSec,
                    spec.languageHint,
                )
                if (ok) {
                    activeLoadSpec = spec
                    _lastError = null
                    _modelInfoFlow.value = AsrModelMetadata.parse(svc.modelInfo)
                    _statusFlow.value = AsrServiceStatus.READY
                } else {
                    activeLoadSpec = null
                    _lastError = runCatching { svc.lastError }.getOrNull()?.takeIf { it.isNotBlank() }
                        ?: "ASR model failed to load"
                    _modelInfoFlow.value = AsrModelMetadata.Unloaded
                    _statusFlow.value = AsrServiceStatus.ERROR
                    diag('E', "IPC", "loadModel returned false: $_lastError")
                }
                ok
            } catch (e: RemoteException) {
                handleRemoteException(e)
                false
            }
        }
    }

    override suspend fun startSession(clearPrevious: Boolean): Boolean = withContext(Dispatchers.IO) {
        val svc = service
        if (svc == null) {
            _lastError = "ML voice service disconnected"
            diag('E', "IPC", "startSession skipped: service=null")
            return@withContext false
        }
        try {
            val ok = svc.startSession(clearPrevious)
            if (!ok) {
                _lastError = runCatching { svc.lastError }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: "Could not start ASR session"
                diag('E', "IPC", "startSession returned false: $_lastError")
            }
            ok
        } catch (e: RemoteException) {
            handleRemoteException(e)
            false
        }
    }

    override fun acceptAudioPcm16(samples: ShortArray): Boolean {
        val svc = service ?: return false
        if (samples.isEmpty()) return true
        val bytes = MyboardAsrEngine.shortsToPcm16Le(samples)
        return try {
            svc.acceptAudioPcm16Le(bytes)
            true
        } catch (e: RemoteException) {
            handleRemoteException(e)
            false
        } finally {
            bytes.fill(0)
        }
    }

    override fun finishSession() {
        val svc = service ?: return
        try {
            svc.finishSession()
        } catch (e: RemoteException) {
            handleRemoteException(e)
        }
    }

    override fun cancelSession() {
        val svc = service ?: return
        try {
            svc.cancelSession()
        } catch (e: RemoteException) {
            handleRemoteException(e)
        }
    }

    override fun notifyIdle(unloadDelayMs: Long) {
        val svc = service ?: return
        try {
            svc.notifyIdle(unloadDelayMs)
        } catch (e: RemoteException) {
            handleRemoteException(e)
        }
    }

    override fun cancelIdleUnload() {
        val svc = service ?: return
        try {
            svc.cancelIdleUnload()
        } catch (e: RemoteException) {
            handleRemoteException(e)
        }
    }

    override fun unloadModel() {
        val svc = service ?: return
        activeLoadSpec = null
        _modelInfoFlow.value = AsrModelMetadata.Unloaded
        _statusFlow.value = AsrServiceStatus.IDLE_UNLOADED
        try {
            svc.unloadModel()
        } catch (e: RemoteException) {
            handleRemoteException(e)
        }
    }

    private fun handleRemoteException(e: RemoteException) {
        if (e is DeadObjectException) {
            Log.w(TAG, ":ml ASR process died during IPC; resetting connection")
            _lastError = "ML voice process crashed or was killed"
            diag('E', "IPC", ":ml ASR DeadObjectException during IPC")
        } else {
            Log.w(TAG, "RemoteException talking to :ml ASR service", e)
            _lastError = "ML voice IPC error"
            diag('E', "IPC", "RemoteException: ${e.javaClass.simpleName}: ${e.message}")
        }
        handleDisconnect()
    }

    companion object {
        private const val TAG = "MyboardAsrClient"
        private const val BIND_TIMEOUT_MS = 5_000L
    }
}
