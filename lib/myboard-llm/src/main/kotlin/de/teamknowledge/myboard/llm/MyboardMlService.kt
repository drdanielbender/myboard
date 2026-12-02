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
 * Isolated ML runtime service running in `android:process=":ml"`.
 *
 * Enforces 4 GB baseline RAM discipline:
 * - Unloads the model after idle timeout (default 60 s after `onFinishInputView`)
 * - Immediately unloads on `TRIM_MEMORY_RUNNING_LOW` / `TRIM_MEMORY_BACKGROUND` / `onLowMemory`
 * - Isolated so LMK kills `:ml` before ever touching `FlorisImeService`
 */
class MyboardMlService : Service() {
    private val engine = MyboardLlmEngine()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val idleToken = Any()
    private val idleGeneration = AtomicLong(0L)
    @Volatile
    private var callback: IMyboardLlmCallback? = null
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "myboard-ml-worker").apply {
            priority = Thread.NORM_PRIORITY
        }
    }

    private fun cancelPendingIdleUnload() {
        idleGeneration.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(idleToken)
    }

    private fun notifyModelUnloaded() {
        runCatching { callback?.onModelUnloaded() }
    }

    private val binder = object : IMyboardLlmService.Stub() {
        override fun loadModel(
            modelPath: String?,
            nCtx: Int,
            nThreads: Int,
            useMmap: Boolean,
        ): Boolean {
            if (modelPath.isNullOrBlank()) return false
            cancelPendingIdleUnload()
            return worker.submit<Boolean> {
                engine.loadModel(modelPath, nCtx, nThreads, useMmap)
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

        override fun clearKvCache() {
            worker.execute {
                engine.clearKvCache()
            }
        }

        override fun getModelInfo(): String {
            return worker.submit<String> {
                engine.getModelInfoRaw()
            }.get()
        }

        override fun isModelLoaded(): Boolean {
            return engine.isLoaded
        }

        override fun predictNextWords(
            contextUtf8: String?,
            maxWords: Int,
            maxSubwordsPerWord: Int,
        ): Array<String>? {
            cancelPendingIdleUnload()
            if (contextUtf8 == null) return emptyArray()
            if (!engine.isLoaded) return null
            return worker.submit<Array<String>?> {
                if (!engine.isLoaded) return@submit null
                engine.predictNextWordsRaw(contextUtf8, maxWords, maxSubwordsPerWord)
            }.get()
        }

        override fun predictPrefixWords(
            contextBeforeWordUtf8: String?,
            prefixUtf8: String?,
            maxWords: Int,
            maxSubwordsPerWord: Int,
        ): Array<String>? {
            cancelPendingIdleUnload()
            if (contextBeforeWordUtf8 == null || prefixUtf8.isNullOrEmpty()) return emptyArray()
            if (!engine.isLoaded) return null
            return worker.submit<Array<String>?> {
                if (!engine.isLoaded) return@submit null
                engine.predictPrefixWordsRaw(contextBeforeWordUtf8, prefixUtf8, maxWords, maxSubwordsPerWord)
            }.get()
        }

        override fun scoreCandidates(
            contextBeforeWordUtf8: String?,
            candidates: Array<String>?,
        ): FloatArray? {
            cancelPendingIdleUnload()
            if (contextBeforeWordUtf8 == null || candidates == null || candidates.isEmpty()) {
                return FloatArray(0)
            }
            if (!engine.isLoaded) return null
            return worker.submit<FloatArray?> {
                if (!engine.isLoaded) return@submit null
                engine.scoreCandidates(contextBeforeWordUtf8, candidates)
            }.get()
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
                            Log.i(TAG, "Idle timeout elapsed; unloading model to release RAM")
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

        override fun registerCallback(cb: IMyboardLlmCallback?) {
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
            Log.i(TAG, "onTrimMemory(level=$level); unloading model immediately")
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
        Log.i(TAG, "onLowMemory(); unloading model immediately")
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
        private const val TAG = "MyboardMlService"
    }
}
