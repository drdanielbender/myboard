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

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import de.teamknowledge.myboard.asr.MyboardAsrEngine
import de.teamknowledge.myboard.diagnostics.MyboardDiagnosticSink
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Abstraction over microphone audio capture so [MyboardVoiceController] can be unit-tested on JVM.
 */
interface MyboardAudioSource {
    val isRecording: Boolean
    fun start(onChunk: (ShortArray) -> Unit, onError: (String) -> Unit): Boolean
    fun stop()
}

/**
 * 16 kHz mono 16-bit PCM microphone recorder running in the active `FlorisImeService` process
 * for reliable Android 11+ foreground-microphone attribution.
 */
class MyboardAudioRecorder(
    private val diagnosticSink: MyboardDiagnosticSink = MyboardDiagnosticSink.NoOp,
) : MyboardAudioSource {
    private val recording = AtomicBoolean(false)
    private var audioRecord: AudioRecord? = null
    private var readerThread: Thread? = null

    override val isRecording: Boolean
        get() = recording.get()

    @SuppressLint("MissingPermission")
    override fun start(onChunk: (ShortArray) -> Unit, onError: (String) -> Unit): Boolean {
        if (!recording.compareAndSet(false, true)) {
            return true
        }
        val minBufBytes = AudioRecord.getMinBufferSize(
            MyboardAsrEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufBytes <= 0) {
            recording.set(false)
            diagnosticSink.error("AUDIO", "getMinBufferSize failed ($minBufBytes)")
            onError("Microphone audio format not supported on this device.")
            return false
        }
        val bufferBytes = maxOf(minBufBytes * 2, CHUNK_SAMPLES * 2 * 4)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MyboardAsrEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferBytes,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize AudioRecord", t)
            diagnosticSink.error("AUDIO", "AudioRecord ctor failed: ${t.javaClass.simpleName}: ${t.message}")
            recording.set(false)
            onError("Could not open microphone: ${t.message ?: t.javaClass.simpleName}")
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            recording.set(false)
            diagnosticSink.error("AUDIO", "AudioRecord state=${record.state} (not initialized)")
            onError("Microphone failed to initialize.")
            return false
        }

        try {
            record.startRecording()
        } catch (t: Throwable) {
            runCatching { record.release() }
            recording.set(false)
            diagnosticSink.error("AUDIO", "startRecording failed: ${t.javaClass.simpleName}: ${t.message}")
            onError("Could not start microphone capture: ${t.message ?: t.javaClass.simpleName}")
            return false
        }

        diagnosticSink.info("AUDIO", "mic start sr=${MyboardAsrEngine.SAMPLE_RATE} minBuf=$minBufBytes buf=$bufferBytes")
        audioRecord = record
        val thread = Thread({
            val buf = ShortArray(CHUNK_SAMPLES)
            var chunks = 0
            var totalSamples = 0L
            var zeroChunks = 0
            var readZeros = 0
            var peakAbs = 0
            try {
                while (recording.get()) {
                    val read = record.read(buf, 0, buf.size)
                    if (read > 0) {
                        chunks++
                        totalSamples += read
                        var chunkPeak = 0
                        for (i in 0 until read) {
                            val absVal = kotlin.math.abs(buf[i].toInt())
                            if (absVal > chunkPeak) chunkPeak = absVal
                        }
                        if (chunkPeak == 0) {
                            zeroChunks++
                        } else if (chunkPeak > peakAbs) {
                            peakAbs = chunkPeak
                        }
                        val chunk = if (read == buf.size) buf.copyOf() else buf.copyOf(read)
                        onChunk(chunk)
                    } else if (read == 0) {
                        readZeros++
                    } else if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_BAD_VALUE) {
                        if (recording.get()) {
                            diagnosticSink.error("AUDIO", "AudioRecord.read error=$read after chunks=$chunks")
                            onError("Microphone read error ($read).")
                        }
                        break
                    } else if (read < 0) {
                        if (recording.get()) {
                            diagnosticSink.error("AUDIO", "AudioRecord.read returned $read after chunks=$chunks")
                            onError("Microphone read error ($read).")
                        }
                        break
                    }
                }
            } catch (t: Throwable) {
                if (recording.get()) {
                    Log.e(TAG, "Audio capture loop failed", t)
                    diagnosticSink.error("AUDIO", "capture loop failed: ${t.javaClass.simpleName}: ${t.message}")
                    onError("Microphone capture interrupted.")
                }
            } finally {
                buf.fill(0)
                val peakNorm = String.format(Locale.US, "%.4f", peakAbs / 32768.0f)
                val summary = "mic stop chunks=$chunks samples=$totalSamples peak=$peakNorm zeroChunks=$zeroChunks readZeros=$readZeros"
                if (chunks == 0 || peakAbs == 0) {
                    diagnosticSink.warn("AUDIO", summary)
                } else {
                    diagnosticSink.info("AUDIO", summary)
                }
            }
        }, "myboard-audio-capture").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        readerThread = thread
        return true
    }

    override fun stop() {
        if (!recording.compareAndSet(true, false)) return
        val record = audioRecord
        audioRecord = null
        runCatching { record?.stop() }
        val thread = readerThread
        readerThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(350L) }
        }
        runCatching { record?.release() }
    }

    companion object {
        private const val TAG = "MyboardAudioRecorder"
        /** 64 ms at 16 kHz = 1024 samples (2048 bytes PCM16). */
        const val CHUNK_SAMPLES = 1024

        /** Computes normalized RMS amplitude in `[0f, 1f]` for silence detection & E Ink level step. */
        fun computeRms(samples: ShortArray): Float {
            if (samples.isEmpty()) return 0f
            var sumSq = 0.0
            for (s in samples) {
                val norm = s / 32768.0
                sumSq += norm * norm
            }
            return sqrt(sumSq / samples.size).toFloat().coerceIn(0f, 1f)
        }

        /** Maps RMS into 4 discrete E Ink-safe steps (`0..3`). */
        fun rmsToDiscreteStep(rms: Float): Int = when {
            rms >= 0.10f -> 3
            rms >= 0.04f -> 2
            rms >= 0.015f -> 1
            else -> 0
        }

        /** Center frequencies (Hz) spanning speech formants for a compact symmetric voice spectrum. */
        private val SPECTRUM_FREQS_HZ = floatArrayOf(
            180f, 320f, 520f, 820f, 1250f, 1850f, 2600f, 3500f,
        )

        /**
         * Computes a lightweight normalized speech spectrum (`0f..1f`) across [SPECTRUM_FREQS_HZ]
         * using Goertzel DFT on a 256-sample Hann-windowed slice of [samples] (<0.05 ms on ARM64),
         * then mirrors it into [barCount] symmetrical capsule heights for the Smartbar.
         */
        fun computeSpectrumBars(samples: ShortArray, barCount: Int = SPECTRUM_BAR_COUNT): FloatArray {
            if (samples.isEmpty() || barCount <= 0) return FloatArray(barCount.coerceAtLeast(0))
            val n = minOf(samples.size, 256)
            val start = samples.size - n
            val windowed = FloatArray(n)
            for (i in 0 until n) {
                val hann = 0.5f * (1f - cos((2.0 * PI * i) / (n - 1).coerceAtLeast(1)).toFloat())
                windowed[i] = (samples[start + i] / 32768.0f) * hann
            }

            val bandEnergies = FloatArray(SPECTRUM_FREQS_HZ.size)
            for (b in SPECTRUM_FREQS_HZ.indices) {
                val omega = (2.0 * PI * SPECTRUM_FREQS_HZ[b]) / MyboardAsrEngine.SAMPLE_RATE
                val coeff = (2.0 * cos(omega)).toFloat()
                var s0 = 0f
                var s1 = 0f
                var s2 = 0f
                for (i in 0 until n) {
                    s0 = windowed[i] + coeff * s1 - s2
                    s2 = s1
                    s1 = s0
                }
                val power = (s1 * s1 + s2 * s2 - coeff * s1 * s2).coerceAtLeast(0f)
                val mag = sqrt(power) / (n * 0.25f)
                // Perceptual log compression maps quiet speech cleanly into [0..1].
                val compressed = (ln(1.0 + mag * 18.0) / ln(1.0 + 18.0)).toFloat().coerceIn(0f, 1f)
                bandEnergies[b] = compressed
            }

            // Mirror bands symmetrically from center outward with a gentle modern bell taper.
            val bars = FloatArray(barCount)
            val half = (barCount - 1) / 2.0f
            for (i in 0 until barCount) {
                val distNorm = if (half > 0f) kotlin.math.abs(i - half) / half else 0f
                val bandPos = distNorm * (bandEnergies.size - 1)
                val lo = bandPos.toInt().coerceIn(0, bandEnergies.size - 1)
                val hi = (lo + 1).coerceAtMost(bandEnergies.size - 1)
                val frac = bandPos - lo
                val raw = bandEnergies[lo] * (1f - frac) + bandEnergies[hi] * frac
                val envelope = 0.45f + 0.55f * cos(distNorm * (PI / 2.0)).toFloat()
                bars[i] = (raw * envelope).coerceIn(0f, 1f)
            }
            return bars
        }

        const val SPECTRUM_BAR_COUNT = 21
    }
}
