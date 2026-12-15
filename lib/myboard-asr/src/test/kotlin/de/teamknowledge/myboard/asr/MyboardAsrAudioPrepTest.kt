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

import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.floats.shouldBeGreaterThan
import io.kotest.matchers.floats.shouldBeLessThanOrEqual
import io.kotest.matchers.floats.shouldBeWithinPercentageOf
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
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

    @Test
    fun `VadInputGain boosts quiet mic speech for Silero VAD without boosting loud mics or noisy rooms`() {
        val gain = VadInputGain()

        // 1. Quiet room followed by quiet speech (peak 0.03): gain ramps up to lift speech for VAD.
        val quietNoise = FloatArray(512) { if (it % 2 == 0) 0.0005f else -0.0005f }
        repeat(6) { gain.conditionForVad(quietNoise) }
        val quietSpeech = FloatArray(512) { if (it % 2 == 0) 0.03f else -0.03f }
        val boostedSpeech = gain.conditionForVad(quietSpeech)
        MyboardAsrEngine.maxAbs(boostedSpeech).shouldBeGreaterThan(0.09f)
        // Original buffer is never mutated.
        quietSpeech[0] shouldBe 0.03f

        // 2. Loud microphone immediately drops gain to 1.0x without clipping.
        val loudSpeech = FloatArray(512) { if (it % 2 == 0) 0.50f else -0.50f }
        val unboostedLoud = gain.conditionForVad(loudSpeech)
        gain.currentGain.shouldBeLessThanOrEqual(1.01f)
        MyboardAsrEngine.maxAbs(unboostedLoud).shouldBeWithinPercentageOf(0.50f, 0.1)

        // 3. Noisy stationary background (~0.012 RMS) caps gain to 1.0x so hum is not amplified.
        gain.reset()
        val loudHum = FloatArray(512) { if (it % 2 == 0) 0.012f else -0.012f }
        repeat(80) { gain.conditionForVad(loudHum) }
        gain.currentGain.shouldBeLessThanOrEqual(1.05f)
    }

    @Test
    fun `computeExpandedSegmentRange anchors first utterance to sample zero and never clips subsequent starts`() {
        val sr = MyboardAsrEngine.SAMPLE_RATE

        // First utterance where Silero VAD triggered late at t=1.2 s -> anchors all the way back to 0!
        val first = MyboardAsrEngine.computeExpandedSegmentRange(
            rawStart = (sr * 1.2).toLong(),
            rawLength = sr,
            lastDecodedEndSample = 0L,
            totalHistorySamples = (sr * 3.0).toLong(),
        ).shouldNotBeNull()
        first.expandedStart shouldBe 0L
        first.rawEnd shouldBe (sr * 2.2).toLong()
        first.expandedEnd shouldBe (sr * 2.2).toLong() + MyboardAsrEngine.POST_ROLL_SAMPLES

        // Second utterance starts right after first.rawEnd (within first's POST_ROLL):
        // because lastDecodedEndSample tracks rawEnd (not expandedEnd), utterance 2's start is NOT clipped.
        val secondRawStart = first.rawEnd + (sr / 10) // 100 ms later
        val second = MyboardAsrEngine.computeExpandedSegmentRange(
            rawStart = secondRawStart,
            rawLength = sr,
            lastDecodedEndSample = first.rawEnd,
            totalHistorySamples = secondRawStart + sr + MyboardAsrEngine.POST_ROLL_SAMPLES,
        ).shouldNotBeNull()
        second.expandedStart shouldBe first.rawEnd
        (second.expandedStart <= secondRawStart).shouldBeTrue()

        // Out-of-bounds segment.start returns null so engine safely falls back to segment.samples.
        MyboardAsrEngine.computeExpandedSegmentRange(
            rawStart = sr * 10L,
            rawLength = sr,
            lastDecodedEndSample = 0L,
            totalHistorySamples = sr * 2L,
        ).shouldBeNull()
    }

    @Test
    fun `findAudibleTailRange rescues short quiet speech surrounded by silence while rejecting room noise`() {
        val sr = MyboardAsrEngine.SAMPLE_RATE

        // 1.5 s silence + 0.35 s ultra-quiet speech (peak 0.0077, matching real device log) + 1.0 s silence.
        // Whole-tail RMS is ~0.002, which old whole-tail 0.012 threshold wrongly skipped!
        val total = (sr * 2.85).toInt()
        val window = FloatArray(total)
        val speechStart = (sr * 1.5).toInt()
        val speechEnd = (sr * 1.85).toInt()
        for (i in speechStart until speechEnd) {
            window[i] = if (i % 4 < 2) 0.0077f else -0.0077f
        }
        val selection = MyboardAsrEngine.findAudibleTailRange(
            windowSamples = window,
            windowStartSample = 0L,
            isFirstUtterance = true,
        ).shouldNotBeNull()
        selection.startSample shouldBe 0L
        (selection.endSample >= speechEnd.toLong()).shouldBeTrue()
        selection.peak.shouldBeWithinPercentageOf(0.0077f, 0.1)

        // Pure low-level room noise (~0.0005) is still cleanly rejected.
        val roomNoise = FloatArray(sr * 2) { if (it % 2 == 0) 0.0005f else -0.0005f }
        MyboardAsrEngine.findAudibleTailRange(
            windowSamples = roomNoise,
            windowStartSample = 0L,
            isFirstUtterance = true,
        ).shouldBeNull()
    }
}
