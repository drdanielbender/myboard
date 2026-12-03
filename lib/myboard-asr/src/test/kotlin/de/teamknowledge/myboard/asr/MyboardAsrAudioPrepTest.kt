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

import io.kotest.matchers.floats.shouldBeWithinPercentageOf
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class MyboardAsrAudioPrepTest {
    @Test
    fun `SessionAudioHistory preserves exact pre-roll slices and wraps cleanly`() {
        val history = SessionAudioHistory(capacity = 8)
        history.append(floatArrayOf(1f, 2f, 3f, 4f, 5f))
        history.slice(0L, 5L).toList() shouldBe listOf(1f, 2f, 3f, 4f, 5f)
        history.slice(1L, 4L).toList() shouldBe listOf(2f, 3f, 4f)

        // Wrap past capacity 8 -> retains samples [2..9] (values 3f..10f)
        history.append(floatArrayOf(6f, 7f, 8f, 9f, 10f))
        history.totalSamples shouldBe 10L
        history.baseSample shouldBe 2L
        history.slice(0L, 10L).toList() shouldBe listOf(3f, 4f, 5f, 6f, 7f, 8f, 9f, 10f)
        history.slice(6L, 10L).toList() shouldBe listOf(7f, 8f, 9f, 10f)

        history.clear()
        history.totalSamples shouldBe 0L
        history.slice(0L, 5L).size shouldBe 0
    }

    @Test
    fun `prepareOfflineSamples pads boundaries and boosts quiet mic capture safely`() {
        val quiet = floatArrayOf(0.05f, -0.05f, 0.025f)
        val prepared = MyboardAsrEngine.prepareOfflineSamples(
            rawSamples = quiet,
            leadingPadSamples = 2,
            trailingPadSamples = 3,
        )
        prepared.size shouldBe 8
        prepared[0] shouldBe 0f
        prepared[1] shouldBe 0f
        // Peak 0.05 boosted to target 0.25 (5x gain <= 6x cap)
        prepared[2].shouldBeWithinPercentageOf(0.25f, 0.1)
        prepared[3].shouldBeWithinPercentageOf(-0.25f, 0.1)
        prepared[5] shouldBe 0f
        prepared[6] shouldBe 0f
        prepared[7] shouldBe 0f
    }

    @Test
    fun `prepareOfflineSamples leaves loud speech unscaled and near-silence unboosted`() {
        val loud = floatArrayOf(0.6f, -0.4f)
        val preparedLoud = MyboardAsrEngine.prepareOfflineSamples(loud, leadingPadSamples = 0, trailingPadSamples = 0)
        preparedLoud.toList() shouldBe listOf(0.6f, -0.4f)

        val noiseFloor = floatArrayOf(0.001f, -0.001f)
        val preparedNoise = MyboardAsrEngine.prepareOfflineSamples(noiseFloor, leadingPadSamples = 0, trailingPadSamples = 0)
        preparedNoise.toList() shouldBe listOf(0.001f, -0.001f)
    }
}
