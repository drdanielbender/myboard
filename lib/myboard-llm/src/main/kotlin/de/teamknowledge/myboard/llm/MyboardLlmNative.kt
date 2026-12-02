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

import android.util.Log

internal object MyboardLlmNative {
    private const val TAG = "MyboardLlmNative"

    val isLibraryLoaded: Boolean = try {
        System.loadLibrary("myboard_llm")
        true
    } catch (t: Throwable) {
        Log.e(TAG, "Failed to load libmyboard_llm.so", t)
        false
    }

    external fun nativeLoadModel(
        path: String,
        nCtx: Int,
        nThreads: Int,
        useMmap: Boolean,
    ): Boolean

    external fun nativeUnloadModel()

    external fun nativeClearKvCache()

    external fun nativeGetModelInfo(): String

    external fun nativePredictNextWords(
        contextUtf8: String,
        maxWords: Int,
        maxSubwordsPerWord: Int,
    ): Array<String>

    external fun nativePredictPrefixWords(
        contextBeforeWordUtf8: String,
        prefixUtf8: String,
        maxWords: Int,
        maxSubwordsPerWord: Int,
    ): Array<String>

    external fun nativeScoreCandidates(
        contextBeforeWordUtf8: String,
        candidates: Array<String>,
    ): FloatArray
}
