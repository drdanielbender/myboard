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

import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.os.HandlerCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Isolated on-device ASR service running inside `android:process=":ml"`.
 *
 * Shares the `:ml` process with `MyboardMlService` while keeping zero Gradle dependency between
 * `:lib:myboard-asr` and `:lib:myboard-llm`. Enforces 4 GB baseline RAM discipline via idle
 * unload and immediate `onTrimMemory` / `onLowMemory` teardown.
 */
class MyboardAsrService : Service() {
    private lateinit var engine: MyboardAsrEngine
    private val mainHandler = Handler(Looper.getMainLooper())
    private val idleToken = Any()
    private val idleGeneration = AtomicLong(0L)

    @Volatile
    private var callback: IMyboardAsrCallback? = null

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "myboard-asr-worker").apply {
            priority = Thread.NORM_PRIORITY
        }
    }

    private val engineListener = object : MyboardAsrEngine.Listener {
        override fun onPartialResult(text: String) {
            deliverCallback("onPartialResult") { it.onPartialResult(text) }
        }

        override fun onUtteranceResult(text: String, startSample: Long, sampleCount: Long) {
            deliverCallback("onUtteranceResult") { it.onUtteranceResult(text, startSample, sampleCount) }
        }

        override fun onSessionFinished() {
            deliverCallback("onSessionFinished") { it.onSessionFinished() }
        }

        override fun onSpeechStateChanged(speechDetected: Boolean) {
            deliverCallback("onSpeechStateChanged") { it.onSpeechStateChanged(speechDetected) }
        }

        override fun onError(message: String) {
            deliverCallback("onError") { it.onError(message) }
        }
    }

    private fun deliverCallback(name: String, block: (IMyboardAsrCallback) -> Unit) {
        val cb = callback
        if (cb == null) {
            Log.w(TAG, "ASR callback null; dropped $name")
            return
        }
        runCatching { block(cb) }.onFailure { err ->
            Log.w(TAG, "ASR callback $name failed", err)
        }
    }

    private fun emitDiagnostic(level: Char, tag: String, message: String) {
        val cb = callback ?: return
        runCatching { cb.onDiagnosticEvent(level.toString(), tag, message) }
    }

    override fun onCreate() {
        super.onCreate()
        engine = MyboardAsrEngine(assets, ::emitDiagnostic)
    }

    private fun cancelPendingIdleUnload() {
        idleGeneration.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(idleToken)
    }

    private fun notifyModelUnloaded() {
        runCatching { callback?.onModelUnloaded() }
    }

    private val binder = object : IMyboardAsrService.Stub() {
        override fun loadModel(
            bundleDir: String?,
            numThreads: Int,
            vadThreshold: Float,
            vadMinSilenceSec: Float,
            vadMaxSpeechSec: Float,
            languageHint: String?,
        ): Boolean {
            if (bundleDir.isNullOrBlank()) return false
            cancelPendingIdleUnload()
            return worker.submit<Boolean> {
                engine.loadModel(
                    bundleDir = bundleDir,
                    numThreads = numThreads,
                    vadThreshold = vadThreshold,
                    vadMinSilenceSec = vadMinSilenceSec,
                    vadMaxSpeechSec = vadMaxSpeechSec,
                    languageHint = languageHint.orEmpty(),
                )
            }.get()
        }

        override fun unloadModel() {
            cancelPendingIdleUnload()
            worker.execute {
                val wasLoaded = engine.isLoaded
                engine.unloadModel()
                if (wasLoaded) {
                    notifyModelUnloaded()
                }
            }
        }

        override fun isModelLoaded(): Boolean = engine.isLoaded

        override fun getModelInfo(): String {
            return worker.submit<String> {
                engine.getModelInfoRaw()
            }.get()
        }

        override fun getLastError(): String = engine.lastError.orEmpty()

        override fun startSession(clearPrevious: Boolean): Boolean {
            cancelPendingIdleUnload()
            return worker.submit<Boolean> {
                engine.startSession(clearPrevious)
            }.get()
        }

        override fun acceptAudioPcm16Le(pcm16Le: ByteArray?) {
            if (pcm16Le == null || pcm16Le.size < 2) return
            cancelPendingIdleUnload()
            // Copy array because Binder buffer may be reused after returning.
            val copy = pcm16Le.copyOf()
            worker.execute {
                try {
                    engine.acceptAudioPcm16Le(copy, engineListener)
                } finally {
                    copy.fill(0)
                }
            }
        }

        override fun finishSession() {
            cancelPendingIdleUnload()
            worker.execute {
                engine.finishSession(engineListener)
            }
        }

        override fun cancelSession() {
            worker.execute {
                engine.cancelSession()
            }
        }

        override fun notifyIdle(unloadDelayMs: Long) {
            val gen = idleGeneration.incrementAndGet()
            mainHandler.removeCallbacksAndMessages(idleToken)
            val delay = unloadDelayMs.coerceAtLeast(1_000L)
            HandlerCompat.postDelayed(
                mainHandler,
                {
                    worker.execute {
                        if (idleGeneration.get() == gen && engine.isLoaded) {
                            Log.i(TAG, "ASR idle timeout elapsed; unloading model to release RAM")
                            emitDiagnostic('I', "ASR", "unload reason=idle_timeout")
                            engine.unloadModel()
                            notifyModelUnloaded()
                        }
                    }
                },
                idleToken,
                delay,
            )
        }

        override fun cancelIdleUnload() {
            cancelPendingIdleUnload()
        }

        override fun registerCallback(cb: IMyboardAsrCallback?) {
            callback = cb
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        val shouldUnload = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        if (shouldUnload) {
            Log.i(TAG, "onTrimMemory(level=$level); unloading ASR model immediately")
            emitDiagnostic('W', "ASR", "unload reason=onTrimMemory level=$level")
            cancelPendingIdleUnload()
            worker.execute {
                val wasLoaded = engine.isLoaded
                engine.unloadModel()
                if (wasLoaded) {
                    notifyModelUnloaded()
                }
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Log.i(TAG, "onLowMemory(); unloading ASR model immediately")
        emitDiagnostic('W', "ASR", "unload reason=onLowMemory")
        cancelPendingIdleUnload()
        worker.execute {
            val wasLoaded = engine.isLoaded
            engine.unloadModel()
            if (wasLoaded) {
                notifyModelUnloaded()
            }
        }
    }

    override fun onDestroy() {
        cancelPendingIdleUnload()
        callback = null
        worker.execute {
            engine.unloadModel()
        }
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MyboardAsrService"
    }
}
