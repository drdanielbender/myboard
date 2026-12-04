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

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class AsrModelInspectorTest {
    @Test
    fun `detects parakeet-ultra-int4 with int4 encoder and external data file`(@TempDir tempDir: File) {
        val bundle = File(tempDir, "parakeet-ultra-int4").apply { mkdirs() }
        File(bundle, "encoder-model.int4.onnx").writeBytes(ByteArray(128))
        File(bundle, "encoder-model.int4.onnx.data").writeBytes(ByteArray(256))
        File(bundle, "decoder-model.int8.onnx").writeBytes(ByteArray(64))
        File(bundle, "joiner-model.int8.onnx").writeBytes(ByteArray(32))
        File(bundle, "tokens.txt").writeText("<blk> 0\n")

        val result = AsrModelInspector.inspect(bundle)
        val valid = result.shouldBeInstanceOf<AsrModelInspector.InspectionResult.Valid>()
        valid.spec.family shouldBe AsrModelFamily.NEMO_TRANSDUCER
        valid.spec.quantizationTag shouldBe "INT4"
        valid.spec.isStreaming.shouldBeFalse()
        valid.spec.hasExternalDataFiles.shouldBeTrue()
        valid.spec.encoderPath.endsWith("encoder-model.int4.onnx").shouldBeTrue()
        valid.spec.decoderPath.endsWith("decoder-model.int8.onnx").shouldBeTrue()
        valid.spec.joinerPath.endsWith("joiner-model.int8.onnx").shouldBeTrue()
        valid.spec.totalSizeBytes shouldBe (128L + 256L + 64L + 32L + "<blk> 0\n".length)
    }

    @Test
    fun `unwraps single nested archive directory and prefers int4 over fp32`(@TempDir tempDir: File) {
        val outer = File(tempDir, "bundle-root").apply { mkdirs() }
        val inner = File(outer, "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int4").apply { mkdirs() }
        File(inner, "encoder.onnx").writeBytes(ByteArray(100))
        File(inner, "encoder.int4.onnx").writeBytes(ByteArray(50))
        File(inner, "decoder.int8.onnx").writeBytes(ByteArray(20))
        File(inner, "joiner.int8.onnx").writeBytes(ByteArray(20))
        File(inner, "tokens.txt").writeText("<blk> 0\n")

        val valid = AsrModelInspector.inspect(outer).shouldBeInstanceOf<AsrModelInspector.InspectionResult.Valid>()
        valid.spec.family shouldBe AsrModelFamily.NEMO_TRANSDUCER
        valid.spec.encoderPath.endsWith("encoder.int4.onnx").shouldBeTrue()
        valid.spec.quantizationTag shouldBe "INT4"
    }

    @Test
    fun `detects whisper multilingual bundle`(@TempDir tempDir: File) {
        val bundle = File(tempDir, "sherpa-onnx-whisper-base").apply { mkdirs() }
        File(bundle, "base-encoder.int8.onnx").writeBytes(ByteArray(64))
        File(bundle, "base-decoder.int8.onnx").writeBytes(ByteArray(64))
        File(bundle, "base-tokens.txt").writeText("a 0\n")

        val valid = AsrModelInspector.inspect(bundle).shouldBeInstanceOf<AsrModelInspector.InspectionResult.Valid>()
        valid.spec.family shouldBe AsrModelFamily.WHISPER
        valid.spec.quantizationTag shouldBe "INT8"
        valid.spec.isStreaming.shouldBeFalse()
    }

    @Test
    fun `detects online streaming zipformer transducer`(@TempDir tempDir: File) {
        val bundle = File(tempDir, "sherpa-onnx-streaming-zipformer-bilingual-de-en").apply { mkdirs() }
        File(bundle, "encoder-epoch-99-avg-1.int8.onnx").writeBytes(ByteArray(64))
        File(bundle, "decoder-epoch-99-avg-1.onnx").writeBytes(ByteArray(32))
        File(bundle, "joiner-epoch-99-avg-1.int8.onnx").writeBytes(ByteArray(32))
        File(bundle, "tokens.txt").writeText("<blk> 0\n")

        val valid = AsrModelInspector.inspect(bundle).shouldBeInstanceOf<AsrModelInspector.InspectionResult.Valid>()
        valid.spec.family shouldBe AsrModelFamily.ONLINE_TRANSDUCER
        valid.spec.isStreaming.shouldBeTrue()
    }

    @Test
    fun `rejects bundle missing tokens file`(@TempDir tempDir: File) {
        val bundle = File(tempDir, "incomplete").apply { mkdirs() }
        File(bundle, "encoder.int4.onnx").writeBytes(ByteArray(32))

        AsrModelInspector.inspect(bundle).shouldBeInstanceOf<AsrModelInspector.InspectionResult.Invalid>()
    }

    @Test
    fun `detects 4bit quantization tag from bundle directory name`(@TempDir tempDir: File) {
        val bundle = File(tempDir, "sherpa-onnx-nemo-parakeet-ultra-4bit").apply { mkdirs() }
        File(bundle, "encoder.onnx").writeBytes(ByteArray(128))
        File(bundle, "decoder.onnx").writeBytes(ByteArray(64))
        File(bundle, "joiner.onnx").writeBytes(ByteArray(32))
        File(bundle, "tokens.txt").writeText("<blk> 0\n")

        val valid = AsrModelInspector.inspect(bundle).shouldBeInstanceOf<AsrModelInspector.InspectionResult.Valid>()
        valid.spec.family shouldBe AsrModelFamily.NEMO_TRANSDUCER
        valid.spec.quantizationTag shouldBe "INT4"
    }

    @Test
    fun `serializes and parses metadata roundtrip`() {
        val meta = AsrModelMetadata(
            loaded = true,
            bundleName = "parakeet-ultra-int4",
            familyName = "NeMo Transducer (Parakeet)",
            quantizationTag = "INT4",
            numThreads = 2,
            isStreaming = false,
        )
        AsrModelMetadata.parse(meta.serialize()) shouldBe meta
    }
}
