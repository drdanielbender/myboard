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

enum class MlServiceStatus {
    DISCONNECTED,
    CONNECTING,
    IDLE_UNLOADED,
    LOADING,
    READY,
    ERROR,
}

data class ModelMetadata(
    val isLoaded: Boolean = false,
    val description: String = "",
    val sizeBytes: Long = 0L,
    val paramCount: Long = 0L,
    val nCtx: Int = 256,
    val nThreads: Int = 2,
    val vocabSize: Int = 0,
) {
    companion object {
        val Unloaded = ModelMetadata(isLoaded = false)

        fun parse(raw: String?): ModelMetadata {
            if (raw.isNullOrBlank()) return Unloaded
            val parts = raw.split("|")
            if (parts.size < 7) return Unloaded
            return ModelMetadata(
                isLoaded = parts[0] == "1",
                description = parts[1],
                sizeBytes = parts[2].toLongOrNull() ?: 0L,
                paramCount = parts[3].toLongOrNull() ?: 0L,
                nCtx = parts[4].toIntOrNull() ?: 256,
                nThreads = parts[5].toIntOrNull() ?: 2,
                vocabSize = parts[6].toIntOrNull() ?: 0,
            )
        }
    }
}

data class NextWordPrediction(
    val word: String,
    val probability: Float,
) {
    companion object {
        fun parse(raw: String): NextWordPrediction? {
            val tab = raw.indexOf('\t')
            if (tab <= 0 || tab + 1 >= raw.length) return null
            val word = raw.substring(0, tab)
            val prob = raw.substring(tab + 1).toFloatOrNull() ?: return null
            return NextWordPrediction(word, prob)
        }
    }
}
