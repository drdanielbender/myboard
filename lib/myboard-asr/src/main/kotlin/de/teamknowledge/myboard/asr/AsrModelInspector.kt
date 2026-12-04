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

import java.io.File

/**
 * Inspects an extracted `sherpa-onnx` model bundle directory and resolves its model family and
 * component paths.
 *
 * Supports:
 * - `parakeet-ultra-int4` / `parakeet-tdt-0.6b-v3` (`encoder*.onnx` incl. `.int4.onnx` + optional
 *   external `.onnx.data`, `decoder*.onnx`, `joiner*.onnx`, `tokens.txt` -> `nemo_transducer`)
 * - Offline & Online Zipformer / Conformer Transducers
 * - Whisper (`*encoder*.onnx`, `*decoder*.onnx`, `*tokens.txt`)
 * - Moonshine v1 & v2 (`*encoder*.onnx`, `*merged_decoder*.onnx` or uncached+cached decoders)
 * - SenseVoice & NeMo EncDec CTC (`*model*.onnx`, `tokens.txt`)
 */
object AsrModelInspector {
    sealed interface InspectionResult {
        data class Valid(val spec: AsrBundleSpec) : InspectionResult
        data class Invalid(val reason: String) : InspectionResult
    }

    fun inspect(rootDir: File, displayNameOverride: String? = null): InspectionResult {
        if (!rootDir.exists() || !rootDir.isDirectory) {
            return InspectionResult.Invalid("Model directory does not exist.")
        }

        val resolvedDir = unwrapSingleChildDirectory(rootDir)
        val files = resolvedDir.listFiles()?.filter { it.isFile }.orEmpty()
        if (files.isEmpty()) {
            return InspectionResult.Invalid("Model directory is empty.")
        }

        val onnxFiles = files.filter { it.name.endsWith(".onnx", ignoreCase = true) }
        val externalDataFiles = files.filter {
            val lower = it.name.lowercase()
            lower.endsWith(".onnx.data") || lower.endsWith(".weights") || lower.endsWith(".external")
        }
        val tokensFile = findTokensFile(files)
            ?: return InspectionResult.Invalid("Missing tokens.txt (or *tokens.txt) in model bundle.")

        if (onnxFiles.isEmpty()) {
            return InspectionResult.Invalid("No .onnx model files found in bundle.")
        }

        val totalSizeBytes = files.sumOf { it.length() }
        val bundleName = displayNameOverride?.takeIf { it.isNotBlank() } ?: rootDir.name
        val contextHint = "$bundleName ${rootDir.name} ${resolvedDir.name} ${onnxFiles.joinToString(" ") { it.name }}".lowercase()
        val quantTag = detectQuantizationTag(onnxFiles, contextHint)

        // 1. Transducer family (encoder + decoder + joiner): Parakeet Ultra int4/int8, Parakeet TDT v3,
        //    NeMo FastConformer, Zipformer (offline or streaming)
        val encoder = pickPreferredOnnx(onnxFiles) { name ->
            name.contains("encoder") && !name.contains("decoder") && !name.contains("joiner")
        }
        val decoder = pickPreferredOnnx(onnxFiles) { name ->
            name.contains("decoder") && !name.contains("uncached") && !name.contains("cached") && !name.contains("merged")
        }
        val joiner = pickPreferredOnnx(onnxFiles) { name ->
            name.contains("joiner")
        }

        if (encoder != null && decoder != null && joiner != null) {
            val isStreaming = (contextHint.contains("streaming") || contextHint.contains("online")) &&
                !contextHint.contains("parakeet") && !contextHint.contains("offline")
            val isNemo = contextHint.contains("parakeet") ||
                contextHint.contains("nemo") ||
                contextHint.contains("tdt") ||
                contextHint.contains("fastconformer") ||
                contextHint.contains("fast-conformer")

            val family = when {
                isStreaming -> AsrModelFamily.ONLINE_TRANSDUCER
                isNemo -> AsrModelFamily.NEMO_TRANSDUCER
                else -> AsrModelFamily.OFFLINE_TRANSDUCER
            }
            return InspectionResult.Valid(
                AsrBundleSpec(
                    bundleDir = resolvedDir.absolutePath,
                    bundleName = bundleName,
                    family = family,
                    tokensPath = tokensFile.absolutePath,
                    encoderPath = encoder.absolutePath,
                    decoderPath = decoder.absolutePath,
                    joinerPath = joiner.absolutePath,
                    quantizationTag = quantTag,
                    totalSizeBytes = totalSizeBytes,
                    hasExternalDataFiles = externalDataFiles.isNotEmpty(),
                ),
            )
        }

        // 2. Moonshine v2 (encoder + merged_decoder) or v1 (preprocess + encode + uncached + cached)
        val mergedDecoder = pickPreferredOnnx(onnxFiles) { it.contains("merged_decoder") || it.contains("merged-decoder") }
        val uncachedDecoder = pickPreferredOnnx(onnxFiles) { it.contains("uncached_decode") || it.contains("uncached-decode") }
        val cachedDecoder = pickPreferredOnnx(onnxFiles) { it.contains("cached_decode") || it.contains("cached-decode") }
        val moonshineEncoder = encoder ?: pickPreferredOnnx(onnxFiles) { it.contains("encode") && !it.contains("decode") }
        val preprocessor = pickPreferredOnnx(onnxFiles) { it.contains("preprocess") }

        if (moonshineEncoder != null && (mergedDecoder != null || (uncachedDecoder != null && cachedDecoder != null))) {
            return InspectionResult.Valid(
                AsrBundleSpec(
                    bundleDir = resolvedDir.absolutePath,
                    bundleName = bundleName,
                    family = AsrModelFamily.MOONSHINE,
                    tokensPath = tokensFile.absolutePath,
                    encoderPath = moonshineEncoder.absolutePath,
                    preprocessorPath = preprocessor?.absolutePath.orEmpty(),
                    uncachedDecoderPath = uncachedDecoder?.absolutePath.orEmpty(),
                    cachedDecoderPath = cachedDecoder?.absolutePath.orEmpty(),
                    mergedDecoderPath = mergedDecoder?.absolutePath.orEmpty(),
                    quantizationTag = quantTag,
                    totalSizeBytes = totalSizeBytes,
                    hasExternalDataFiles = externalDataFiles.isNotEmpty(),
                ),
            )
        }

        // 3. Whisper (encoder + decoder without joiner)
        if (encoder != null && decoder != null) {
            return InspectionResult.Valid(
                AsrBundleSpec(
                    bundleDir = resolvedDir.absolutePath,
                    bundleName = bundleName,
                    family = AsrModelFamily.WHISPER,
                    tokensPath = tokensFile.absolutePath,
                    encoderPath = encoder.absolutePath,
                    decoderPath = decoder.absolutePath,
                    quantizationTag = quantTag,
                    totalSizeBytes = totalSizeBytes,
                    hasExternalDataFiles = externalDataFiles.isNotEmpty(),
                ),
            )
        }

        // 4. Single-file CTC models (SenseVoice or NeMo EncDec CTC)
        val singleModel = pickPreferredOnnx(onnxFiles) { it.contains("model") } ?: pickPreferredOnnx(onnxFiles) { true }
        if (singleModel != null) {
            val family = if (contextHint.contains("sense-voice") || contextHint.contains("sensevoice")) {
                AsrModelFamily.SENSE_VOICE
            } else {
                AsrModelFamily.NEMO_CTC
            }
            return InspectionResult.Valid(
                AsrBundleSpec(
                    bundleDir = resolvedDir.absolutePath,
                    bundleName = bundleName,
                    family = family,
                    tokensPath = tokensFile.absolutePath,
                    singleModelPath = singleModel.absolutePath,
                    quantizationTag = quantTag,
                    totalSizeBytes = totalSizeBytes,
                    hasExternalDataFiles = externalDataFiles.isNotEmpty(),
                ),
            )
        }

        return InspectionResult.Invalid(
            "Unrecognized sherpa-onnx bundle layout. Expected Parakeet/Transducer (encoder+decoder+joiner+tokens.txt), Whisper (encoder+decoder+tokens.txt), Moonshine, or CTC (model.onnx+tokens.txt).",
        )
    }

    /**
     * Unwraps up to 2 levels of single-child subdirectories (common when extracting `.tar.bz2`
     * releases that contain a single top-level directory).
     */
    fun unwrapSingleChildDirectory(dir: File): File {
        var current = dir
        repeat(2) {
            val children = current.listFiles()?.filter { !it.name.startsWith(".") }.orEmpty()
            if (children.size == 1 && children[0].isDirectory) {
                current = children[0]
            } else {
                return current
            }
        }
        return current
    }

    private fun findTokensFile(files: List<File>): File? {
        return files.firstOrNull { it.name.equals("tokens.txt", ignoreCase = true) }
            ?: files.firstOrNull { it.name.lowercase().endsWith("tokens.txt") }
            ?: files.firstOrNull {
                val lower = it.name.lowercase()
                lower.startsWith("tokens") && lower.endsWith(".txt")
            }
    }

    /**
     * Prefers lower-precision mobile-friendly quantization when multiple variants coexist in a
     * bundle (`int4`/`q4` > `int8`/`q8` > `fp16` > default `.onnx`).
     */
    private fun pickPreferredOnnx(onnxFiles: List<File>, predicate: (String) -> Boolean): File? {
        val matches = onnxFiles.filter { predicate(it.name.lowercase()) }
        if (matches.isEmpty()) return null
        return matches.minByOrNull { file ->
            val name = file.name.lowercase()
            when {
                name.contains("int4") || name.contains("q4") || name.contains("4bit") -> 0
                name.contains("int8") || name.contains("q8") || name.contains("8bit") -> 1
                name.contains("fp16") -> 2
                else -> 3
            }
        }
    }

    private fun detectQuantizationTag(onnxFiles: List<File>, contextHint: String): String {
        val names = onnxFiles.map { it.name.lowercase() }
        return when {
            names.any { it.contains("int4") || it.contains("q4") || it.contains("4bit") } ||
                contextHint.contains("int4") || contextHint.contains("4bit") -> "INT4"
            names.any { it.contains("int8") || it.contains("q8") || it.contains("8bit") } ||
                contextHint.contains("int8") || contextHint.contains("8bit") -> "INT8"
            names.any { it.contains("fp16") } -> "FP16"
            else -> "FP32"
        }
    }
}
