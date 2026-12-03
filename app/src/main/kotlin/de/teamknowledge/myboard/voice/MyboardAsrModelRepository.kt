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

package de.teamknowledge.myboard.voice

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import de.teamknowledge.myboard.asr.AsrBundleSpec
import de.teamknowledge.myboard.asr.AsrModelInspector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.ArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream

/**
 * Strictly offline repository for user-imported `sherpa-onnx` ASR model bundles under
 * `filesDir/myboard/asr-models/`.
 *
 * Supports:
 * - Archive import via SAF `OpenDocument` (`.tar.bz2`, `.tbz2`, `.tar.gz`, `.tgz`, `.tar`, `.zip`)
 * - Extracted folder import via SAF `OpenDocumentTree`
 * - Strict zip-slip canonical path validation and automatic `sherpa-onnx` layout inspection
 *   (including `parakeet-ultra-int4` with `.int4.onnx` and optional `.onnx.data`).
 */
class MyboardAsrModelRepository(
    private val modelsRootDir: File,
) {
    constructor(context: Context) : this(File(context.filesDir, ASR_MODELS_SUBDIR))

    data class ImportedAsrModel(
        val id: String,
        val spec: AsrBundleSpec,
        val exceedsBaselineRamWarning: Boolean,
    )

    sealed interface ImportResult {
        data class Success(val model: ImportedAsrModel) : ImportResult
        data class Error(val message: String) : ImportResult
    }

    fun listModels(): List<ImportedAsrModel> {
        if (!modelsRootDir.isDirectory) return emptyList()
        return modelsRootDir.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.mapNotNull { dir -> inspectBundleDir(dir) }
            ?.sortedBy { it.id.lowercase() }
            .orEmpty()
    }

    fun getModel(id: String): ImportedAsrModel? {
        val dir = resolveSafeBundleDir(id) ?: return null
        return inspectBundleDir(dir)
    }

    fun deleteModel(id: String): Boolean {
        val dir = resolveSafeBundleDir(id) ?: return false
        return dir.deleteRecursively()
    }

    fun inspectBundleDir(dir: File): ImportedAsrModel? {
        if (!dir.isDirectory) return null
        val valid = AsrModelInspector.inspect(dir, displayNameOverride = dir.name)
            as? AsrModelInspector.InspectionResult.Valid ?: return null
        return ImportedAsrModel(
            id = dir.name,
            spec = valid.spec,
            exceedsBaselineRamWarning = valid.spec.totalSizeBytes > RAM_WARNING_THRESHOLD_BYTES,
        )
    }

    suspend fun importArchiveFromUri(context: Context, uri: Uri): ImportResult = withContext(Dispatchers.IO) {
        if (!modelsRootDir.exists() && !modelsRootDir.mkdirs()) {
            return@withContext ImportResult.Error("Could not create private ASR models directory.")
        }

        val displayName = queryDisplayName(context, uri) ?: "asr-model.tar.bz2"
        val baseId = sanitizeBundleName(stripArchiveExtensions(displayName))
        val stagingDir = File(modelsRootDir, ".import-${System.nanoTime()}.tmp")
        if (!stagingDir.mkdirs()) {
            return@withContext ImportResult.Error("Could not create temporary staging folder.")
        }

        try {
            val stream = context.contentResolver.openInputStream(uri)
                ?: return@withContext ImportResult.Error("Unable to open selected archive.")

            stream.use { input ->
                extractArchiveStream(input, displayName, stagingDir)
            }
            finalizeStagedBundle(stagingDir, baseId)
        } catch (e: SecurityException) {
            stagingDir.deleteRecursively()
            ImportResult.Error("Rejected archive: ${e.message ?: "unsafe entry path"}")
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            ImportResult.Error("Archive import failed: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    suspend fun importDirectoryFromTreeUri(context: Context, treeUri: Uri): ImportResult = withContext(Dispatchers.IO) {
        if (!modelsRootDir.exists() && !modelsRootDir.mkdirs()) {
            return@withContext ImportResult.Error("Could not create private ASR models directory.")
        }

        val rootDocId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Throwable) {
            return@withContext ImportResult.Error("Invalid folder URI selected.")
        }
        val folderName = queryTreeDisplayName(context, treeUri, rootDocId) ?: "asr-bundle"
        val baseId = sanitizeBundleName(folderName)
        val stagingDir = File(modelsRootDir, ".import-${System.nanoTime()}.tmp")
        if (!stagingDir.mkdirs()) {
            return@withContext ImportResult.Error("Could not create temporary staging folder.")
        }

        try {
            val copiedCount = copyDocumentTree(
                context = context,
                treeUri = treeUri,
                parentDocId = rootDocId,
                destDir = stagingDir,
                depth = 0,
            )
            if (copiedCount == 0) {
                stagingDir.deleteRecursively()
                return@withContext ImportResult.Error("Selected folder contains no files.")
            }
            maybeSupplyBundledParakeetTokens(context, stagingDir, baseId)
            finalizeStagedBundle(stagingDir, baseId)
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            ImportResult.Error("Folder import failed: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * Imports a user-selected set of loose model files (e.g., `encoder.int4.onnx`,
     * `decoder.int8.onnx`, `joiner.int8.onnx`, `tokens.txt` multi-selected directly from
     * `Download/`) into a new validated bundle folder under `filesDir/myboard/asr-models/`.
     */
    suspend fun importFilesFromUris(
        context: Context,
        uris: List<Uri>,
        preferredBundleName: String? = null,
    ): ImportResult = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) {
            return@withContext ImportResult.Error("No files selected.")
        }
        if (!modelsRootDir.exists() && !modelsRootDir.mkdirs()) {
            return@withContext ImportResult.Error("Could not create private ASR models directory.")
        }

        val stagingDir = File(modelsRootDir, ".import-${System.nanoTime()}.tmp")
        if (!stagingDir.mkdirs()) {
            return@withContext ImportResult.Error("Could not create temporary staging folder.")
        }

        try {
            val copiedNames = mutableListOf<String>()
            for (uri in uris) {
                val rawName = queryDisplayName(context, uri)
                    ?.substringAfterLast('/')
                    ?.substringAfterLast('\\')
                    ?.trim()
                    .orEmpty()
                if (rawName.isBlank() || rawName == "." || rawName == "..") continue
                val normalizedName = normalizeDuplicateDownloadName(rawName)
                val outFile = safeChildFile(stagingDir, normalizedName)
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IOException("Unable to open selected file '$rawName'.")
                input.use { src ->
                    FileOutputStream(outFile).use { dst ->
                        src.copyTo(dst, bufferSize = 64 * 1024)
                    }
                }
                copiedNames.add(normalizedName.lowercase())
            }

            if (copiedNames.isEmpty()) {
                stagingDir.deleteRecursively()
                return@withContext ImportResult.Error("Could not read any of the selected files.")
            }

            val inferredId = preferredBundleName?.takeIf { it.isNotBlank() }
                ?: inferMultiFileBundleName(copiedNames)
            maybeSupplyBundledParakeetTokens(context, stagingDir, inferredId)
            finalizeStagedBundle(stagingDir, sanitizeBundleName(inferredId))
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            ImportResult.Error("File import failed: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun maybeSupplyBundledParakeetTokens(
        context: Context,
        stagingDir: File,
        bundleIdHint: String,
    ) {
        val targetDir = AsrModelInspector.unwrapSingleChildDirectory(stagingDir)
        val files = targetDir.listFiles()?.filter { it.isFile }.orEmpty()
        val hasTokens = files.any {
            val lower = it.name.lowercase()
            lower == "tokens.txt" || lower.endsWith("tokens.txt") || (lower.startsWith("tokens") && lower.endsWith(".txt"))
        }
        if (hasTokens) return

        val onnxNames = files.filter { it.name.endsWith(".onnx", ignoreCase = true) }.map { it.name.lowercase() }
        val hasTransducerTriplet = onnxNames.any { it.contains("encoder") } &&
            onnxNames.any { it.contains("decoder") } &&
            onnxNames.any { it.contains("joiner") }
        val looksLikeParakeet = bundleIdHint.lowercase().contains("parakeet") ||
            onnxNames.any { it.contains("int4") || it.contains("parakeet") }
        if (!hasTransducerTriplet || !looksLikeParakeet) return

        runCatching {
            context.assets.open(BUNDLED_PARAKEET_TOKENS_ASSET).use { input ->
                FileOutputStream(File(targetDir, "tokens.txt")).use { output ->
                    input.copyTo(output)
                }
            }
        }
    }

    private fun finalizeStagedBundle(stagingDir: File, baseId: String): ImportResult {
        when (val inspection = AsrModelInspector.inspect(stagingDir, displayNameOverride = baseId)) {
            is AsrModelInspector.InspectionResult.Invalid -> {
                stagingDir.deleteRecursively()
                return ImportResult.Error(inspection.reason)
            }
            is AsrModelInspector.InspectionResult.Valid -> {
                // Flatten nested single-directory archive structure so bundleDir is directly modelsRootDir/<id>
                val effectiveSource = File(inspection.spec.bundleDir)
                val targetDir = resolveUniqueTargetDir(baseId)
                val moved = if (effectiveSource.canonicalFile == stagingDir.canonicalFile) {
                    stagingDir.renameTo(targetDir)
                } else {
                    val ok = effectiveSource.renameTo(targetDir)
                    stagingDir.deleteRecursively()
                    ok
                }
                if (!moved) {
                    targetDir.deleteRecursively()
                    stagingDir.deleteRecursively()
                    return ImportResult.Error("Failed to finalize imported ASR bundle.")
                }
                val finalModel = inspectBundleDir(targetDir)
                    ?: return ImportResult.Error("Imported bundle failed post-copy verification.")
                return ImportResult.Success(finalModel)
            }
        }
    }

    private fun copyDocumentTree(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        destDir: File,
        depth: Int,
    ): Int {
        if (depth > MAX_TREE_DEPTH) return 0
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        var fileCount = 0
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                val childDocId = cursor.getString(idIdx) ?: continue
                val childName = cursor.getString(nameIdx) ?: continue
                val mimeType = cursor.getString(mimeIdx) ?: ""
                if (childName.startsWith(".") || childName.contains('/') || childName.contains('\\') || childName == "..") {
                    continue
                }
                if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                    val subDir = File(destDir, childName)
                    if (subDir.mkdirs() || subDir.isDirectory) {
                        fileCount += copyDocumentTree(context, treeUri, childDocId, subDir, depth + 1)
                    }
                } else {
                    if (fileCount >= MAX_ARCHIVE_ENTRIES) {
                        throw IOException("Folder exceeds maximum file limit ($MAX_ARCHIVE_ENTRIES).")
                    }
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childDocId)
                    val outFile = safeChildFile(destDir, childName)
                    context.contentResolver.openInputStream(docUri)?.use { input ->
                        FileOutputStream(outFile).use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                        }
                    }
                    fileCount++
                }
            }
        }
        return fileCount
    }

    private fun resolveSafeBundleDir(id: String): File? {
        if (id.isBlank() || id.contains('/') || id.contains('\\') || id.contains("..") || id.startsWith(".")) {
            return null
        }
        val dir = File(modelsRootDir, id)
        return if (dir.isDirectory) dir else null
    }

    private fun resolveUniqueTargetDir(baseId: String): File {
        var candidate = File(modelsRootDir, baseId)
        var counter = 2
        while (candidate.exists()) {
            candidate = File(modelsRootDir, "$baseId-$counter")
            counter++
        }
        return candidate
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun queryTreeDisplayName(context: Context, treeUri: Uri, rootDocId: String): String? {
        return try {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            context.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Throwable) {
            rootDocId.substringAfterLast('/').substringAfterLast(':')
        }
    }

    companion object {
        const val ASR_MODELS_SUBDIR = "myboard/asr-models"
        const val BUNDLED_PARAKEET_TOKENS_ASSET = "myboard/asr/parakeet_v3_tokens.txt"
        const val RAM_WARNING_THRESHOLD_BYTES = 450L * 1024L * 1024L
        private const val MAX_ARCHIVE_ENTRIES = 512
        private const val MAX_TOTAL_EXTRACTED_BYTES = 2L * 1024L * 1024L * 1024L
        private const val MAX_TREE_DEPTH = 3

        /**
         * Extracts a `.tar.bz2`, `.tar.gz`, `.tar`, or `.zip` stream into [destDir] with strict
         * zip-slip canonical path checking and total-size/entry-count limits.
         */
        internal fun extractArchiveStream(
            rawInput: InputStream,
            fileNameHint: String,
            destDir: File,
        ) {
            val pushback = PushbackInputStream(BufferedInputStream(rawInput, 64 * 1024), 4)
            val magic = ByteArray(4)
            val read = pushback.read(magic)
            if (read <= 0) throw IOException("Archive is empty.")
            pushback.unread(magic, 0, read)

            val lowerName = fileNameHint.lowercase()
            val isZip = (read >= 2 && magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte()) ||
                lowerName.endsWith(".zip")
            val isBzip2 = (read >= 3 && magic[0] == 'B'.code.toByte() && magic[1] == 'Z'.code.toByte() && magic[2] == 'h'.code.toByte()) ||
                lowerName.endsWith(".bz2") || lowerName.endsWith(".tbz2")
            val isGzip = (read >= 2 && magic[0] == 0x1F.toByte() && magic[1] == 0x8B.toByte()) ||
                lowerName.endsWith(".gz") || lowerName.endsWith(".tgz")

            val archiveStream: ArchiveInputStream<*> = when {
                isZip -> ZipArchiveInputStream(pushback)
                isBzip2 -> TarArchiveInputStream(BZip2CompressorInputStream(pushback, true))
                isGzip -> TarArchiveInputStream(GzipCompressorInputStream(pushback))
                lowerName.endsWith(".tar") -> TarArchiveInputStream(pushback)
                else -> throw IOException(
                    "Unsupported archive format '$fileNameHint'. Expected .tar.bz2, .tar.gz, .tar, or .zip.",
                )
            }

            val destCanonicalRoot = destDir.canonicalFile.path + File.separator
            var entries = 0
            var totalWritten = 0L
            val buffer = ByteArray(64 * 1024)

            archiveStream.use { ais ->
                while (true) {
                    val entry = ais.nextEntry ?: break
                    entries++
                    if (entries > MAX_ARCHIVE_ENTRIES) {
                        throw IOException("Archive contains too many entries (>$MAX_ARCHIVE_ENTRIES).")
                    }
                    val entryName = entry.name.trimStart('/')
                    if (entryName.isEmpty()) continue

                    val outFile = File(destDir, entryName)
                    val outCanonical = outFile.canonicalPath
                    if (!outCanonical.startsWith(destCanonicalRoot)) {
                        throw SecurityException("Zip-slip path traversal detected: ${entry.name}")
                    }

                    if (entry.isDirectory) {
                        if (!outFile.exists() && !outFile.mkdirs()) {
                            throw IOException("Could not create directory ${entry.name}")
                        }
                    } else {
                        val parent = outFile.parentFile
                        if (parent != null && !parent.exists() && !parent.mkdirs()) {
                            throw IOException("Could not create parent directory for ${entry.name}")
                        }
                        FileOutputStream(outFile).use { fos ->
                            while (true) {
                                val count = ais.read(buffer)
                                if (count < 0) break
                                totalWritten += count
                                if (totalWritten > MAX_TOTAL_EXTRACTED_BYTES) {
                                    throw IOException("Archive exceeds maximum extracted size limit (2 GB).")
                                }
                                fos.write(buffer, 0, count)
                            }
                        }
                    }
                }
            }
        }

        internal fun safeChildFile(destDir: File, childName: String): File {
            val outFile = File(destDir, childName)
            val rootPrefix = destDir.canonicalFile.path + File.separator
            if (!outFile.canonicalPath.startsWith(rootPrefix)) {
                throw SecurityException("Unsafe file name: $childName")
            }
            return outFile
        }

        internal fun stripArchiveExtensions(fileName: String): String {
            var name = fileName.trim()
            val suffixes = listOf(".tar.bz2", ".tar.gz", ".tbz2", ".tgz", ".tar", ".zip")
            for (suffix in suffixes) {
                if (name.lowercase().endsWith(suffix)) {
                    name = name.dropLast(suffix.length)
                    break
                }
            }
            return name.ifBlank { "asr-model" }
        }

        internal fun sanitizeBundleName(raw: String): String {
            val cleaned = raw.trim()
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .trimStart('.')
                .take(80)
            return cleaned.ifBlank { "asr-model" }
        }

        /**
         * Strips Android browser duplicate suffixes like `"tokens (1).txt"` -> `"tokens.txt"` or
         * `"encoder.int4 (2).onnx"` -> `"encoder.int4.onnx"` so re-downloaded files validate cleanly.
         */
        internal fun normalizeDuplicateDownloadName(rawName: String): String {
            val dupRegex = Regex("^(.+?)\\s*\\(\\d+\\)(\\.[^.]+)$")
            val match = dupRegex.matchEntire(rawName.trim())
            return if (match != null) {
                match.groupValues[1].trimEnd() + match.groupValues[2]
            } else {
                rawName.trim()
            }
        }

        internal fun inferMultiFileBundleName(lowerFileNames: List<String>): String {
            return when {
                lowerFileNames.any { it.contains("encoder") && it.contains("int4") } -> "parakeet-ultra-int4"
                lowerFileNames.any { it.contains("encoder") } &&
                    lowerFileNames.any { it.contains("decoder") } &&
                    lowerFileNames.any { it.contains("joiner") } -> "parakeet-transducer"
                lowerFileNames.any { it.contains("whisper") } -> "whisper-asr"
                else -> "asr-bundle"
            }
        }
    }
}
