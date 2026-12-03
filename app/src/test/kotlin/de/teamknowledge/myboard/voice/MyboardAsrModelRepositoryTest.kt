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
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeTrue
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
    fun `extracts tar-bz2 parakeet-ultra-int4 archive and validates bundle`(@TempDir tempDir: File) {
        val archiveBytes = ByteArrayOutputStream().apply {
            BZip2CompressorOutputStream(this).use { bz2 ->
                TarArchiveOutputStream(bz2).use { tar ->
                    fun add(path: String, bytes: ByteArray) {
                        val entry = TarArchiveEntry(path).apply { size = bytes.size.toLong() }
                        tar.putArchiveEntry(entry)
                        tar.write(bytes)
                        tar.closeArchiveEntry()
                    }
                    add("parakeet-ultra-int4/encoder.int4.onnx", ByteArray(64))
                    add("parakeet-ultra-int4/encoder.int4.onnx.data", ByteArray(128))
                    add("parakeet-ultra-int4/decoder.int8.onnx", ByteArray(32))
                    add("parakeet-ultra-int4/joiner.int8.onnx", ByteArray(32))
                    add("parakeet-ultra-int4/tokens.txt", "<blk> 0\n".toByteArray())
                }
            }
        }.toByteArray()

        val dest = File(tempDir, "parakeet-ultra-int4").apply { mkdirs() }
        MyboardAsrModelRepository.extractArchiveStream(
            ByteArrayInputStream(archiveBytes),
            "parakeet-ultra-int4.tar.bz2",
            dest,
        )

        val repo = MyboardAsrModelRepository(tempDir)
        val model = repo.getModel("parakeet-ultra-int4")!!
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
        MyboardAsrModelRepository.stripArchiveExtensions("parakeet-ultra-int4.tar.bz2") shouldBe "parakeet-ultra-int4"
        MyboardAsrModelRepository.stripArchiveExtensions("whisper-base.tar.gz") shouldBe "whisper-base"
        MyboardAsrModelRepository.stripArchiveExtensions("bundle.zip") shouldBe "bundle"
    }

    @Test
    fun `normalizes duplicate browser download filenames and infers parakeet-ultra-int4 bundle name`() {
        MyboardAsrModelRepository.normalizeDuplicateDownloadName("tokens (1).txt") shouldBe "tokens.txt"
        MyboardAsrModelRepository.normalizeDuplicateDownloadName("encoder.int4 (2).onnx") shouldBe "encoder.int4.onnx"
        MyboardAsrModelRepository.normalizeDuplicateDownloadName("decoder.int8.onnx") shouldBe "decoder.int8.onnx"
        MyboardAsrModelRepository.inferMultiFileBundleName(
            listOf("encoder.int4.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"),
        ) shouldBe "parakeet-ultra-int4"
    }
}
