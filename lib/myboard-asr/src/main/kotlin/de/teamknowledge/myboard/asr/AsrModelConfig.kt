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

/**
 * Supported `sherpa-onnx` ASR model families auto-detected from an imported bundle directory.
 */
enum class AsrModelFamily(
    val wireName: String,
    val displayName: String,
    val isStreaming: Boolean,
) {
    /** Parakeet Ultra (`int4`/`int8`), Parakeet TDT v3, and NeMo FastConformer Transducers. */
    NEMO_TRANSDUCER("nemo_transducer", "NeMo Transducer (Parakeet)", false),
    /** Standard offline Zipformer / Conformer transducer. */
    OFFLINE_TRANSDUCER("transducer", "Offline Transducer", false),
    /** OpenAI Whisper multilingual encoder-decoder. */
    WHISPER("whisper", "Whisper", false),
    /** Moonshine v1 (4-file) or v2 (encoder + merged_decoder). */
    MOONSHINE("moonshine", "Moonshine", false),
    /** SenseVoice multilingual CTC. */
    SENSE_VOICE("sense_voice", "SenseVoice", false),
    /** NeMo EncDec CTC single-model bundle. */
    NEMO_CTC("nemo_ctc", "NeMo CTC", false),
    /** True streaming OnlineRecognizer transducer (e.g. Streaming Zipformer). */
    ONLINE_TRANSDUCER("online_transducer", "Streaming Transducer", true),
    ;

    companion object {
        fun fromWireName(name: String): AsrModelFamily? = entries.firstOrNull { it.wireName == name }
    }
}

/**
 * Resolved file layout for an imported `sherpa-onnx` ASR model bundle.
 */
data class AsrBundleSpec(
    val bundleDir: String,
    val bundleName: String,
    val family: AsrModelFamily,
    val tokensPath: String,
    val encoderPath: String = "",
    val decoderPath: String = "",
    val joinerPath: String = "",
    val singleModelPath: String = "",
    val preprocessorPath: String = "",
    val uncachedDecoderPath: String = "",
    val cachedDecoderPath: String = "",
    val mergedDecoderPath: String = "",
    val quantizationTag: String = "",
    val totalSizeBytes: Long = 0L,
    val hasExternalDataFiles: Boolean = false,
) {
    val isStreaming: Boolean
        get() = family.isStreaming

    val summaryLabel: String
        get() = buildString {
            append(family.displayName)
            if (quantizationTag.isNotEmpty()) {
                append(" (")
                append(quantizationTag)
                append(")")
            }
        }
}

enum class AsrServiceStatus {
    DISCONNECTED,
    CONNECTING,
    IDLE_UNLOADED,
    LOADING,
    READY,
    ERROR,
}

data class AsrModelMetadata(
    val loaded: Boolean,
    val bundleName: String,
    val familyName: String,
    val quantizationTag: String,
    val numThreads: Int,
    val isStreaming: Boolean,
) {
    val description: String
        get() = if (!loaded) {
            "Unloaded"
        } else {
            buildString {
                append(bundleName.ifBlank { familyName })
                if (quantizationTag.isNotEmpty()) {
                    append(" [")
                    append(quantizationTag)
                    append("]")
                }
            }
        }

    fun serialize(): String =
        "${if (loaded) 1 else 0}|$numThreads|${if (isStreaming) 1 else 0}|$familyName|$quantizationTag|$bundleName"

    companion object {
        val Unloaded = AsrModelMetadata(
            loaded = false,
            bundleName = "",
            familyName = "",
            quantizationTag = "",
            numThreads = 0,
            isStreaming = false,
        )

        fun parse(raw: String?): AsrModelMetadata {
            if (raw.isNullOrBlank()) return Unloaded
            val parts = raw.split('|', limit = 6)
            if (parts.size < 6) return Unloaded
            val loaded = parts[0] == "1"
            val threads = parts[1].toIntOrNull() ?: 0
            val streaming = parts[2] == "1"
            return AsrModelMetadata(
                loaded = loaded,
                familyName = parts[3],
                quantizationTag = parts[4],
                bundleName = parts[5],
                numThreads = threads,
                isStreaming = streaming,
            )
        }
    }
}
