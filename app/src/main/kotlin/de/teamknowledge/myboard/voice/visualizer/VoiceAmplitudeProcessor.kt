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

package de.teamknowledge.myboard.voice.visualizer

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Configuration for adaptive-gain, zero-allocation RMS amplitude tracking.
 *
 * Android `VOICE_RECOGNITION` microphone gain varies by ~30 dB across devices (from ~0.001 RMS on
 * unboosted hardware paths up to ~0.12 RMS on boosted mics). The adaptive noise floor and peak
 * envelope automatically calibrate to the active device without hardcoded device checks.
 */
data class VoiceAmplitudeConfig(
    /** Initial noise-floor estimate before room calibration converges. */
    val initialNoiseFloor: Float = 0.00025f,
    /** Absolute minimum RMS speech gate regardless of how quiet the room is. */
    val minAbsGate: Float = 0.00045f,
    /** Noise-floor multiplier used as the live speech gate (`max(minAbsGate, noiseFloor * mult)`). */
    val noiseGateMultiplier: Float = 2.2f,
    /** Initial peak RMS envelope (immediately scales upward for high-gain microphones). */
    val initialPeakRms: Float = 0.0035f,
    /** Minimum peak RMS envelope so quiet rooms do not over-amplify faint clicks. */
    val minPeakRms: Float = 0.0030f,
    /** Immediate upward attack factor on incoming audio chunks (`1f` = instant onset). */
    val attackAlpha: Float = 1.0f,
    /** Fast release factor on quieter chunks so pauses collapse directly to a flat line. */
    val releaseAlpha: Float = 0.58f,
    /** Threshold below which decaying amplitude snaps cleanly to `0f` (flat line). */
    val flatSnapThreshold: Float = 0.03f,
) {
    init {
        require(initialNoiseFloor > 0f) { "initialNoiseFloor must be > 0" }
        require(minAbsGate > 0f) { "minAbsGate must be > 0" }
        require(noiseGateMultiplier >= 1.1f) { "noiseGateMultiplier must be >= 1.1" }
        require(initialPeakRms > 0f) { "initialPeakRms must be > 0" }
        require(minPeakRms > 0f) { "minPeakRms must be > 0" }
        require(attackAlpha in 0.05f..1f) { "attackAlpha must be in [0.05, 1]" }
        require(releaseAlpha in 0.05f..1f) { "releaseAlpha must be in [0.05, 1]" }
        require(flatSnapThreshold in 0.001f..0.25f) { "flatSnapThreshold must be in [0.001, 0.25]" }
    }
}

/**
 * Zero-allocation real-time adaptive RMS envelope tracker for instant voice onset and direct
 * collapse to a flat line during speaking pauses across both low-gain and high-gain Android mics.
 *
 * Operates purely on the microphone RMS already computed by `MyboardAudioRecorder` — decoupled
 * from Silero VAD's 600 ms utterance-endpointing tail so the waveform drops immediately when
 * you stop talking.
 */
class VoiceAmplitudeProcessor(
    val config: VoiceAmplitudeConfig = VoiceAmplitudeConfig(),
) {
    var noiseFloorEstimate: Float = config.initialNoiseFloor
        private set

    var peakEnvelope: Float = config.initialPeakRms
        private set

    private var prevRms: Float = 0f

    /** Live normalized target amplitude in `[0f, 1f]`. `0f` means silence (flat line). */
    var targetAmplitude: Float = 0f
        private set

    val isSpeechActive: Boolean
        get() = targetAmplitude > 0f

    fun reset() {
        noiseFloorEstimate = config.initialNoiseFloor
        peakEnvelope = config.initialPeakRms
        prevRms = 0f
        targetAmplitude = 0f
    }

    /**
     * Incorporates a normalized RMS measurement in `[0f, 1f]`.
     * Performs zero heap allocations and no frequency-domain/spectral analysis.
     */
    fun onRmsSample(rms: Float): Float {
        val safeRms = rms.coerceIn(0f, 1f)

        // 1. Track adaptive noise floor: fast downward on quiet chunks, slow upward ONLY on
        //    near-floor or stationary ambient hum (never climbing into modulated speech).
        if (safeRms < noiseFloorEstimate) {
            noiseFloorEstimate = (noiseFloorEstimate + (safeRms - noiseFloorEstimate) * NOISE_DOWN_ALPHA)
                .coerceAtLeast(MIN_NOISE_FLOOR)
        } else {
            val isStationary = abs(safeRms - prevRms) <= safeRms * STATIONARY_REL_TOLERANCE
            if (safeRms < noiseFloorEstimate * 2.0f || (isStationary && safeRms < MAX_ADAPTIVE_NOISE_FLOOR)) {
                noiseFloorEstimate = (noiseFloorEstimate + (safeRms - noiseFloorEstimate) * NOISE_UP_ALPHA)
                    .coerceAtMost(MAX_ADAPTIVE_NOISE_FLOOR)
            }
        }
        prevRms = safeRms

        // 2. Apply adaptive speech gate + adaptive peak AGC.
        val gate = maxOf(config.minAbsGate, noiseFloorEstimate * config.noiseGateMultiplier)
        val above = safeRms - gate
        val peakFloor = maxOf(config.minPeakRms, noiseFloorEstimate * 6.0f)

        val normalized = if (above <= 0f) {
            peakEnvelope = maxOf(peakFloor, peakEnvelope * PEAK_IDLE_DECAY)
            0f
        } else {
            if (above > peakEnvelope) {
                peakEnvelope = above
            } else {
                peakEnvelope = maxOf(peakFloor, peakEnvelope * PEAK_ACTIVE_DECAY)
            }
            val linear = (above / peakEnvelope).coerceIn(0f, 1f)
            // Perceptual sqrt lift makes soft speech onset immediately visible on the first chunk.
            sqrt(linear)
        }

        // 3. Instant upward attack, snappy collapse toward 0f on pauses.
        val alpha = if (normalized >= targetAmplitude) config.attackAlpha else config.releaseAlpha
        val next = targetAmplitude + alpha * (normalized - targetAmplitude)
        targetAmplitude = if (next < config.flatSnapThreshold) 0f else next.coerceAtMost(1f)
        return targetAmplitude
    }

    companion object {
        private const val MIN_NOISE_FLOOR = 0.00010f
        private const val MAX_ADAPTIVE_NOISE_FLOOR = 0.020f
        private const val NOISE_DOWN_ALPHA = 0.30f
        private const val NOISE_UP_ALPHA = 0.03f
        private const val STATIONARY_REL_TOLERANCE = 0.15f
        private const val PEAK_IDLE_DECAY = 0.992f
        private const val PEAK_ACTIVE_DECAY = 0.996f
    }
}
