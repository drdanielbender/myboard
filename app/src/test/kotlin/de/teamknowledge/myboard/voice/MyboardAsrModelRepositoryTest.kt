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

import de.teamknowledge.myboard.asr.AsrModelFamily
import de.teamknowledge.myboard.ml.ModelImportProgress
import de.teamknowledge.myboard.ml.ModelImportStage
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MyboardAsrModelRepositoryTest {
    @Test
    fun `extracts tar-bz2 parakeet-ultra-4bit archive, validates bundle, and reports progress`(@TempDir tempDir: File) {
        val archiveBytes = ByteArrayOutputStream().apply {
            BZip2CompressorOutputStream(this).use { bz2 ->
                TarArchiveOutputStream(bz2).use { tar ->
                    fun add(path: String, bytes: ByteArray) {
                        val entry = TarArchiveEntry(path).apply { size = bytes.size.toLong() }
                        tar.putArchiveEntry(entry)
                        tar.write(bytes)
                        tar.closeArchiveEntry()
                    }
                    add("sherpa-onnx-nemo-parakeet-ultra-4bit/encoder.int4.onnx", ByteArray(64))
                    add("sherpa-onnx-nemo-parakeet-ultra-4bit/encoder.int4.onnx.data", ByteArray(128))
                    add("sherpa-onnx-nemo-parakeet-ultra-4bit/decoder.int8.onnx", ByteArray(32))
                    add("sherpa-onnx-nemo-parakeet-ultra-4bit/joiner.int8.onnx", ByteArray(32))
                    add("sherpa-onnx-nemo-parakeet-ultra-4bit/tokens.txt", "<blk> 0\n".toByteArray())
                }
            }
        }.toByteArray()

        val seenEntries = mutableListOf<String>()
        var lastCompressedRead = 0L
        var lastUncompressedWritten = 0L
        var lastFileCount = 0

        val dest = File(tempDir, "sherpa-onnx-nemo-parakeet-ultra-4bit").apply { mkdirs() }
        MyboardAsrModelRepository.extractArchiveStream(
            rawInput = ByteArrayInputStream(archiveBytes),
            fileNameHint = "sherpa-onnx-nemo-parakeet-ultra-4bit.tar.bz2",
            destDir = dest,
            onProgress = { compressedRead, uncompressedWritten, currentEntry, fileCount ->
                lastCompressedRead = compressedRead
                lastUncompressedWritten = uncompressedWritten
                lastFileCount = fileCount
                if (currentEntry != null) seenEntries.add(currentEntry)
            },
        )

        lastCompressedRead shouldBeGreaterThan 0L
        lastUncompressedWritten shouldBe (64L + 128L + 32L + 32L + "<blk> 0\n".length)
        lastFileCount shouldBe 5
        seenEntries.contains("encoder.int4.onnx").shouldBeTrue()
        seenEntries.contains("tokens.txt").shouldBeTrue()

        val repo = MyboardAsrModelRepository(tempDir)
        val model = repo.getModel("sherpa-onnx-nemo-parakeet-ultra-4bit")!!
        model.spec.family shouldBe AsrModelFamily.NEMO_TRANSDUCER
        model.spec.quantizationTag shouldBe "INT4"
        model.spec.hasExternalDataFiles.shouldBeTrue()
    }

    @Test
    fun `rejects zip-slip traversal entry`(@TempDir tempDir: File) {
        val zipBytes = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.putNextEntry(ZipEntry("../../escaped.txt"))
                zos.write("malicious".toByteArray())
                zos.closeEntry()
            }
        }.toByteArray()

        val dest = File(tempDir, "staging").apply { mkdirs() }
        shouldThrow<SecurityException> {
            MyboardAsrModelRepository.extractArchiveStream(
                ByteArrayInputStream(zipBytes),
                "bad.zip",
                dest,
            )
        }
    }

    @Test
    fun `strips common archive extensions cleanly`() {
        MyboardAsrModelRepository.stripArchiveExtensions("sherpa-onnx-nemo-parakeet-ultra-4bit.tar.bz2") shouldBe
            "sherpa-onnx-nemo-parakeet-ultra-4bit"
        MyboardAsrModelRepository.stripArchiveExtensions("whisper-base.tar.gz") shouldBe "whisper-base"
        MyboardAsrModelRepository.stripArchiveExtensions("bundle.zip") shouldBe "bundle"
    }

    @Test
    fun `computes model import progress fraction safely`() {
        val determinate = ModelImportProgress(
            stage = ModelImportStage.TRANSFERRING,
            sourceName = "sherpa-onnx-nemo-parakeet-ultra-4bit.tar.bz2",
            bytesProcessed = 50L,
            totalBytes = 100L,
        )
        determinate.fraction shouldBe 0.5f

        val overflow = determinate.copy(bytesProcessed = 150L)
        overflow.fraction shouldBe 1.0f

        val indeterminate = determinate.copy(totalBytes = -1L)
        indeterminate.fraction shouldBe null
    }
}
