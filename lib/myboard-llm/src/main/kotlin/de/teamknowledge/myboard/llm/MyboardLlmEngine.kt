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

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * In-process engine wrapper hosted inside `MyboardMlService` (`:ml` process).
 */
class MyboardLlmEngine {
    private val loaded = AtomicBoolean(false)
    @Volatile
    private var loadedPath: String? = null
    @Volatile
    private var loadedThreads: Int = DEFAULT_THREADS
    @Volatile
    private var loadedCtx: Int = DEFAULT_CTX

    val isLoaded: Boolean get() = loaded.get()

    fun loadModel(
        modelPath: String,
        nCtx: Int = DEFAULT_CTX,
        nThreads: Int = DEFAULT_THREADS,
        useMmap: Boolean = true,
    ): Boolean {
        if (!MyboardLlmNative.isLibraryLoaded) return false
        val clampedCtx = nCtx.coerceIn(64, 1024)
        val clampedThreads = nThreads.coerceIn(1, 6)
        if (loaded.get() && loadedPath == modelPath && loadedCtx == clampedCtx && loadedThreads == clampedThreads) {
            return true
        }
        val file = File(modelPath)
        if (!file.isFile || !file.canRead()) return false

        val ok = MyboardLlmNative.nativeLoadModel(modelPath, clampedCtx, clampedThreads, useMmap)
        loaded.set(ok)
        if (ok) {
            loadedPath = modelPath
            loadedCtx = clampedCtx
            loadedThreads = clampedThreads
        } else {
            loadedPath = null
        }
        return ok
    }

    fun unloadModel() {
        if (!MyboardLlmNative.isLibraryLoaded) return
        MyboardLlmNative.nativeUnloadModel()
        loaded.set(false)
        loadedPath = null
    }

    fun clearKvCache() {
        if (!MyboardLlmNative.isLibraryLoaded || !loaded.get()) return
        MyboardLlmNative.nativeClearKvCache()
    }

    fun getModelInfoRaw(): String {
        if (!MyboardLlmNative.isLibraryLoaded) return ""
        return MyboardLlmNative.nativeGetModelInfo()
    }

    fun predictNextWordsRaw(
        contextUtf8: String,
        maxWords: Int,
        maxSubwordsPerWord: Int,
    ): Array<String> {
        if (!MyboardLlmNative.isLibraryLoaded || !loaded.get()) return emptyArray()
        return MyboardLlmNative.nativePredictNextWords(contextUtf8, maxWords, maxSubwordsPerWord)
    }

    fun predictPrefixWordsRaw(
        contextBeforeWordUtf8: String,
        prefixUtf8: String,
        maxWords: Int,
        maxSubwordsPerWord: Int,
    ): Array<String> {
        if (!MyboardLlmNative.isLibraryLoaded || !loaded.get() || prefixUtf8.isEmpty()) return emptyArray()
        return MyboardLlmNative.nativePredictPrefixWords(
            contextBeforeWordUtf8,
            prefixUtf8,
            maxWords,
            maxSubwordsPerWord,
        )
    }

    fun scoreCandidates(
        contextBeforeWordUtf8: String,
        candidates: Array<String>,
    ): FloatArray {
        if (!MyboardLlmNative.isLibraryLoaded || !loaded.get() || candidates.isEmpty()) {
            return FloatArray(candidates.size) { -100f }
        }
        return MyboardLlmNative.nativeScoreCandidates(contextBeforeWordUtf8, candidates)
    }

    companion object {
        const val DEFAULT_CTX = 256
        const val DEFAULT_THREADS = 2
    }
}
