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

import kotlin.math.abs

/**
 * Noise-floor-aware adaptive gain conditioning for Silero VAD input.
 *
 * Android microphones vary by ~30 dB across devices. Silero VAD loses sensitivity on quiet
 * unboosted captures (peak ~0.015–0.08), causing clipped initial words or missed utterances.
 * This stage:
 * - Leaves normal/loud microphones (`peak >= 0.25`) untouched at `1.0x`.
 * - Gently lifts quiet microphones toward ~0.25 peak (capped at [MAX_GAIN]) so Silero VAD
 *   triggers cleanly on soft speech onsets.
 * - Caps gain against the estimated stationary room noise floor so background hum is never
 *   amplified into false VAD triggers.
 */
internal class VadInputGain {
    private var noiseFloorRms: Float = INITIAL_NOISE_FLOOR
    private var peakEnvelope: Float = INITIAL_PEAK_ENVELOPE
    private var prevRms: Float = 0f

    var currentGain: Float = 1.0f
        private set

    fun reset() {
        noiseFloorRms = INITIAL_NOISE_FLOOR
        peakEnvelope = INITIAL_PEAK_ENVELOPE
        prevRms = 0f
        currentGain = 1.0f
    }

    /**
     * Returns a newly allocated gain-conditioned copy of [rawChunk] for Silero VAD without
     * mutating [rawChunk]. Caller must zero the returned array after feeding VAD.
     */
    fun conditionForVad(rawChunk: FloatArray): FloatArray {
        if (rawChunk.isEmpty()) return FloatArray(0)

        val rms = MyboardAsrEngine.computeRms(rawChunk)
        val peak = MyboardAsrEngine.maxAbs(rawChunk)

        // Do not let bit-exact digital zero frames (e.g., HAL warm-up) pull down noiseFloorRms.
        if (peak == 0f) {
            return rawChunk.copyOf()
        }

        // Update stationary noise-floor estimate: fast downward on quiet chunks, slow upward
        // only on near-floor or steady ambient hum (never tracking modulated speech bursts).
        if (rms < noiseFloorRms) {
            noiseFloorRms = (noiseFloorRms + (rms - noiseFloorRms) * NOISE_DOWN_ALPHA)
                .coerceAtLeast(MIN_NOISE_FLOOR)
        } else {
            val isStationary = abs(rms - prevRms) <= rms * STATIONARY_REL_TOLERANCE
            if (rms < noiseFloorRms * 1.8f || (isStationary && rms < MAX_NOISE_FLOOR)) {
                noiseFloorRms = (noiseFloorRms + (rms - noiseFloorRms) * NOISE_UP_ALPHA)
                    .coerceAtMost(MAX_NOISE_FLOOR)
            }
        }
        prevRms = rms

        // Instant upward peak tracking so loud mics drop to 1.0x on the very first chunk;
        // slow downward decay so soft syllables remain lifted smoothly.
        peakEnvelope = if (peak > peakEnvelope) {
            peak
        } else {
            maxOf(MIN_PEAK_ENVELOPE, peakEnvelope * PEAK_DECAY)
        }

        val maxNoiseSafeGain = (MAX_BOOSTED_NOISE_RMS / noiseFloorRms).coerceIn(1.0f, MAX_GAIN)
        val desiredGain = (TARGET_PEAK / peakEnvelope).coerceIn(1.0f, MAX_GAIN)
        val targetGain = minOf(desiredGain, maxNoiseSafeGain)

        // Drop gain immediately on loud input to avoid clipping; lift smoothly on quiet input
        // (faster on initial quiet speech chunks so the very first word is not delayed).
        currentGain = if (targetGain < currentGain) {
            targetGain
        } else {
            val alpha = if (rms > noiseFloorRms * 2.0f) GAIN_SPEECH_ATTACK_ALPHA else GAIN_IDLE_ATTACK_ALPHA
            currentGain + (targetGain - currentGain) * alpha
        }

        if (currentGain <= 1.01f) {
            return rawChunk.copyOf()
        }
        val out = FloatArray(rawChunk.size)
        val g = currentGain
        for (i in rawChunk.indices) {
            out[i] = (rawChunk[i] * g).coerceIn(-1.0f, 1.0f)
        }
        return out
    }

    companion object {
        private const val INITIAL_NOISE_FLOOR = 0.0004f
        private const val MIN_NOISE_FLOOR = 0.0002f
        private const val MAX_NOISE_FLOOR = 0.025f
        private const val MAX_BOOSTED_NOISE_RMS = 0.008f
        private const val INITIAL_PEAK_ENVELOPE = 0.025f
        private const val MIN_PEAK_ENVELOPE = 0.010f
        private const val TARGET_PEAK = 0.25f
        private const val MAX_GAIN = 20.0f
        private const val NOISE_DOWN_ALPHA = 0.25f
        private const val NOISE_UP_ALPHA = 0.03f
        private const val STATIONARY_REL_TOLERANCE = 0.15f
        private const val PEAK_DECAY = 0.995f
        private const val GAIN_SPEECH_ATTACK_ALPHA = 0.50f
        private const val GAIN_IDLE_ATTACK_ALPHA = 0.25f
    }
}
