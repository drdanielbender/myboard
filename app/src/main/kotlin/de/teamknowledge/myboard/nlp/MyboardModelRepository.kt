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

package de.teamknowledge.myboard.nlp

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import de.teamknowledge.myboard.ml.ModelImportProgress
import de.teamknowledge.myboard.ml.ModelImportStage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Strictly offline repository for user-imported `.gguf` models under `filesDir/myboard/models/`.
 *
 * Validates the binary GGUF magic header (`"GGUF"` + supported little-endian version) before
 * accepting an imported file via Android's Storage Access Framework (`OpenDocument`).
 */
class MyboardModelRepository(
    private val modelsDir: File,
) {
    constructor(context: Context) : this(File(context.filesDir, MODELS_SUBDIR))

    data class ImportedGgufModel(
        val fileName: String,
        val filePath: String,
        val sizeBytes: Long,
        val ggufVersion: Int,
        val exceedsBaselineRamWarning: Boolean,
    )

    sealed interface HeaderValidation {
        data class Valid(val version: Int) : HeaderValidation
        data class Invalid(val reason: String) : HeaderValidation
    }

    sealed interface ImportResult {
        data class Success(val model: ImportedGgufModel) : ImportResult
        data class Error(val message: String) : ImportResult
    }

    fun listModels(): List<ImportedGgufModel> {
        if (!modelsDir.isDirectory) return emptyList()
        return modelsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) && !it.name.endsWith(".tmp") }
            ?.mapNotNull { file -> inspectModelFile(file) }
            ?.sortedBy { it.fileName.lowercase() }
            .orEmpty()
    }

    fun getModelFile(fileName: String): File? {
        if (fileName.isBlank() || fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) {
            return null
        }
        val file = File(modelsDir, fileName)
        return if (file.isFile && file.canRead()) file else null
    }

    fun deleteModel(fileName: String): Boolean {
        val file = getModelFile(fileName) ?: return false
        return file.delete()
    }

    fun inspectModelFile(file: File): ImportedGgufModel? {
        if (!file.isFile || !file.canRead()) return null
        val validation = try {
            FileInputStream(file).use { validateGgufHeader(it) }
        } catch (_: Throwable) {
            return null
        }
        val version = (validation as? HeaderValidation.Valid)?.version ?: return null
        val size = file.length()
        return ImportedGgufModel(
            fileName = file.name,
            filePath = file.absolutePath,
            sizeBytes = size,
            ggufVersion = version,
            exceedsBaselineRamWarning = size > RAM_WARNING_THRESHOLD_BYTES,
        )
    }

    suspend fun importFromUri(
        context: Context,
        uri: Uri,
        onProgress: (ModelImportProgress) -> Unit = {},
    ): ImportResult = withContext(Dispatchers.IO) {
        if (!modelsDir.exists() && !modelsDir.mkdirs()) {
            return@withContext ImportResult.Error("Could not create private models directory.")
        }

        val (rawName, totalBytes) = queryUriMetadata(context, uri)
        val rawDisplayName = rawName ?: "model.gguf"
        val safeName = sanitizeFileName(rawDisplayName)
        val targetFile = resolveUniqueTargetFile(safeName)
        val tempFile = File(modelsDir, ".import-${System.nanoTime()}.tmp")

        onProgress(
            ModelImportProgress(
                stage = ModelImportStage.PREPARING,
                sourceName = safeName,
                bytesProcessed = 0L,
                totalBytes = totalBytes,
                currentItemName = "Checking GGUF header",
            ),
        )

        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: return@withContext ImportResult.Error("Unable to open selected file.")

            var copiedBytes = 0L
            input.use { stream ->
                val headerBytes = ByteArray(8)
                val headerRead = readFully(stream, headerBytes)
                if (headerRead < 8) {
                    return@withContext ImportResult.Error("File is too small to be a valid GGUF model.")
                }
                when (val validation = validateGgufHeaderBytes(headerBytes)) {
                    is HeaderValidation.Invalid -> {
                        return@withContext ImportResult.Error(validation.reason)
                    }
                    is HeaderValidation.Valid -> {
                        var lastEmitMs = 0L
                        FileOutputStream(tempFile).use { out ->
                            out.write(headerBytes, 0, headerRead)
                            copiedBytes = headerRead.toLong()
                            onProgress(
                                ModelImportProgress(
                                    stage = ModelImportStage.TRANSFERRING,
                                    sourceName = safeName,
                                    bytesProcessed = copiedBytes,
                                    totalBytes = totalBytes,
                                    currentItemName = "Copying GGUF v${validation.version} weights",
                                ),
                            )
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = stream.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                copiedBytes += n
                                val now = System.currentTimeMillis()
                                if (now - lastEmitMs >= PROGRESS_THROTTLE_MS) {
                                    lastEmitMs = now
                                    onProgress(
                                        ModelImportProgress(
                                            stage = ModelImportStage.TRANSFERRING,
                                            sourceName = safeName,
                                            bytesProcessed = copiedBytes,
                                            totalBytes = totalBytes,
                                            currentItemName = "Copying GGUF v${validation.version} weights",
                                        ),
                                    )
                                }
                            }
                            out.fd.sync()
                        }
                    }
                }
            }

            onProgress(
                ModelImportProgress(
                    stage = ModelImportStage.VALIDATING,
                    sourceName = safeName,
                    bytesProcessed = if (totalBytes > 0L) totalBytes else copiedBytes,
                    totalBytes = totalBytes,
                    currentItemName = "Verifying GGUF model integrity",
                ),
            )

            val tempInspection = inspectModelFile(tempFile)
            if (tempInspection == null) {
                tempFile.delete()
                return@withContext ImportResult.Error("Imported file failed GGUF verification.")
            }

            onProgress(
                ModelImportProgress(
                    stage = ModelImportStage.FINALIZING,
                    sourceName = safeName,
                    bytesProcessed = if (totalBytes > 0L) totalBytes else copiedBytes,
                    totalBytes = totalBytes,
                    currentItemName = "Installing into offline storage",
                ),
            )

            if (!tempFile.renameTo(targetFile)) {
                tempFile.delete()
                return@withContext ImportResult.Error("Failed to finalize imported model file.")
            }

            val model = inspectModelFile(targetFile)
                ?: run {
                    targetFile.delete()
                    return@withContext ImportResult.Error("Imported file failed GGUF verification.")
                }

            ImportResult.Success(model)
        } catch (t: Throwable) {
            tempFile.delete()
            ImportResult.Error(t.message ?: "Import failed.")
        }
    }

    private fun resolveUniqueTargetFile(baseName: String): File {
        val candidate = File(modelsDir, baseName)
        if (!candidate.exists()) return candidate
        val stem = baseName.removeSuffix(".gguf")
        var idx = 1
        while (idx < 1000) {
            val numbered = File(modelsDir, "${stem}_$idx.gguf")
            if (!numbered.exists()) return numbered
            idx++
        }
        return File(modelsDir, "${stem}_${System.currentTimeMillis()}.gguf")
    }

    private fun queryUriMetadata(context: Context, uri: Uri): Pair<String?, Long> {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameCol = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndex(OpenableColumns.SIZE)
                    val name = if (nameCol >= 0 && !cursor.isNull(nameCol)) cursor.getString(nameCol) else null
                    val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else -1L
                    name to size
                } else {
                    null to -1L
                }
            } ?: (null to -1L)
        } catch (_: Throwable) {
            null to -1L
        }
    }

    private fun readFully(stream: InputStream, dest: ByteArray): Int {
        var offset = 0
        while (offset < dest.size) {
            val n = stream.read(dest, offset, dest.size - offset)
            if (n < 0) break
            offset += n
        }
        return offset
    }

    companion object {
        const val MODELS_SUBDIR = "myboard/models"
        /** Warn on models > 350 MB because 4 GB baseline devices target ~170-220 MB GGUFs (Gemma-3-270M Q4_K_M). */
        const val RAM_WARNING_THRESHOLD_BYTES = 350L * 1024L * 1024L
        private const val PROGRESS_THROTTLE_MS = 80L

        fun validateGgufHeader(stream: InputStream): HeaderValidation {
            val header = ByteArray(8)
            var offset = 0
            while (offset < 8) {
                val n = stream.read(header, offset, 8 - offset)
                if (n < 0) break
                offset += n
            }
            if (offset < 8) {
                return HeaderValidation.Invalid("File is shorter than 8 bytes (not a GGUF file).")
            }
            return validateGgufHeaderBytes(header)
        }

        fun validateGgufHeaderBytes(header: ByteArray): HeaderValidation {
            if (header.size < 8) {
                return HeaderValidation.Invalid("Incomplete GGUF header.")
            }
            val isMagicValid = header[0] == 'G'.code.toByte() &&
                header[1] == 'G'.code.toByte() &&
                header[2] == 'U'.code.toByte() &&
                header[3] == 'F'.code.toByte()
            if (!isMagicValid) {
                return HeaderValidation.Invalid("Invalid file header: expected GGUF magic bytes.")
            }
            val version = ByteBuffer.wrap(header, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (version !in 1..10) {
                return HeaderValidation.Invalid("Unsupported GGUF format version ($version).")
            }
            return HeaderValidation.Valid(version)
        }

        fun sanitizeFileName(rawName: String): String {
            val base = rawName.substringAfterLast('/').substringAfterLast('\\').trim()
            val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_")
                .trimStart('.')
                .ifEmpty { "model.gguf" }
            return if (cleaned.endsWith(".gguf", ignoreCase = true)) cleaned else "$cleaned.gguf"
        }

        fun formatByteSize(bytes: Long): String {
            if (bytes <= 0L) return "0 B"
            val mb = bytes / (1024.0 * 1024.0)
            return if (mb >= 1024.0) {
                String.format("%.2f GB", mb / 1024.0)
            } else if (mb >= 1.0) {
                String.format("%.1f MB", mb)
            } else {
                String.format("%.0f KB", bytes / 1024.0)
            }
        }
    }
}
