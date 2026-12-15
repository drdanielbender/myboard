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
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.util.Log
import de.teamknowledge.myboard.asr.MyboardAsrEngine
import de.teamknowledge.myboard.diagnostics.MyboardDiagnosticSink
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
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
 *
 * Design notes for MediaTek / Qualcomm reliability:
 * - Uses `MediaRecorder.AudioSource.MIC` as primary source (fast HAL startup, normal speech gain,
 *   avoids `VOICE_RECOGNITION` DSP spin-up delays and hotword silencing) with automatic fallback
 *   to `VOICE_RECOGNITION` if startup fails or Android delivers continuous all-zero / silenced frames.
 * - Uses `AudioRecord.Builder` with `setContext(context)` on Android 12+ (API 31+) for proper
 *   attribution, a generous ~512 ms hardware ring buffer to survive cold ONNX model load jitter,
 *   and `THREAD_PRIORITY_AUDIO` on the reader thread.
 * - Serializes [start] and [stop] cleanly so back-to-back sessions never overlap two live
 *   `AudioRecord` handles or release a record concurrently with `read()`.
 */
class MyboardAudioRecorder(
    private val context: Context? = null,
    private val diagnosticSink: MyboardDiagnosticSink = MyboardDiagnosticSink.NoOp,
) : MyboardAudioSource {
    private val lifecycleLock = Any()
    private val recordSwapLock = Any()
    private val recording = AtomicBoolean(false)

    private var activeRecordRef: AudioRecord? = null
    private var readerThread: Thread? = null

    override val isRecording: Boolean
        get() = recording.get()

    @SuppressLint("MissingPermission")
    override fun start(onChunk: (ShortArray) -> Unit, onError: (String) -> Unit): Boolean {
        synchronized(lifecycleLock) {
            // Always finish tearing down any prior capture before opening a new AudioRecord handle.
            stopLocked()

            val minBufBytes = AudioRecord.getMinBufferSize(
                MyboardAsrEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBufBytes <= 0) {
                diagnosticSink.error("AUDIO", "getMinBufferSize failed ($minBufBytes)")
                onError("Microphone audio format not supported on this device.")
                return false
            }
            // ~512 ms ring buffer (16 KB) prevents overruns while ONNX model cold-loads on 4 GB SoCs
            // without adding read latency (read() still returns every 32 ms = 512 samples).
            val bufferBytes = maxOf(minBufBytes * 4, CHUNK_SAMPLES * 2 * 16)

            var initialSource = PRIMARY_AUDIO_SOURCE
            var initialRecord = openAndStartRecord(initialSource, bufferBytes)
            if (initialRecord == null) {
                diagnosticSink.warn(
                    "AUDIO",
                    "primary source=${sourceName(initialSource)} failed; retrying ${sourceName(FALLBACK_AUDIO_SOURCE)}",
                )
                initialSource = FALLBACK_AUDIO_SOURCE
                initialRecord = openAndStartRecord(initialSource, bufferBytes)
            }
            if (initialRecord == null) {
                onError("Could not start microphone capture.")
                return false
            }

            diagnosticSink.info(
                "AUDIO",
                "mic start source=${sourceName(initialSource)} sr=${MyboardAsrEngine.SAMPLE_RATE} " +
                    "minBuf=$minBufBytes buf=$bufferBytes",
            )

            synchronized(recordSwapLock) {
                activeRecordRef = initialRecord
                recording.set(true)
            }

            val startSource = initialSource
            val startRecord = initialRecord
            val thread = Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                runCaptureLoop(
                    initialRecord = startRecord,
                    initialSource = startSource,
                    bufferBytes = bufferBytes,
                    onChunk = onChunk,
                    onError = onError,
                )
            }, "myboard-audio-capture").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            readerThread = thread
            return true
        }
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        val recordToStop = synchronized(recordSwapLock) {
            recording.set(false)
            val current = activeRecordRef
            activeRecordRef = null
            current
        }
        runCatching { recordToStop?.stop() }

        val thread = readerThread
        readerThread = null
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(STOP_JOIN_TIMEOUT_MS) }
            // Only release here if the reader thread is definitely no longer running
            // (normally the reader thread's own finally block already released it).
            if (!thread.isAlive) {
                runCatching { recordToStop?.release() }
            }
        } else if (thread == null) {
            runCatching { recordToStop?.release() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openAndStartRecord(audioSource: Int, bufferBytes: Int): AudioRecord? {
        val record = try {
            val builder = AudioRecord.Builder()
                .setAudioSource(audioSource)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(MyboardAsrEngine.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(bufferBytes)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && context != null) {
                builder.setContext(context)
            }
            builder.build()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize AudioRecord (source=${sourceName(audioSource)})", t)
            diagnosticSink.error(
                "AUDIO",
                "AudioRecord build failed source=${sourceName(audioSource)}: ${t.javaClass.simpleName}: ${t.message}",
            )
            return null
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            diagnosticSink.error(
                "AUDIO",
                "AudioRecord state=${record.state} source=${sourceName(audioSource)} (not initialized)",
            )
            return null
        }

        try {
            record.startRecording()
        } catch (t: Throwable) {
            runCatching { record.release() }
            diagnosticSink.error(
                "AUDIO",
                "startRecording failed source=${sourceName(audioSource)}: ${t.javaClass.simpleName}: ${t.message}",
            )
            return null
        }

        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            runCatching { record.stop() }
            runCatching { record.release() }
            diagnosticSink.error(
                "AUDIO",
                "AudioRecord recordingState=${record.recordingState} source=${sourceName(audioSource)}",
            )
            return null
        }

        return record
    }

    private fun runCaptureLoop(
        initialRecord: AudioRecord,
        initialSource: Int,
        bufferBytes: Int,
        onChunk: (ShortArray) -> Unit,
        onError: (String) -> Unit,
    ) {
        val buf = ShortArray(CHUNK_SAMPLES)
        var currentRecord = initialRecord
        var currentSource = initialSource
        var didFallback = (initialSource != PRIMARY_AUDIO_SOURCE)
        var chunks = 0
        var totalSamples = 0L
        var zeroChunks = 0
        var leadingZeroChunks = 0
        var consecutiveLeadingZeroChunks = 0
        var seenNonZeroAudio = false
        var readZeros = 0
        var peakAbs = 0
        var everSilenced = false

        try {
            while (recording.get()) {
                val read = currentRecord.read(buf, 0, buf.size)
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
                        if (!seenNonZeroAudio) {
                            leadingZeroChunks++
                            consecutiveLeadingZeroChunks++
                        }
                    } else {
                        seenNonZeroAudio = true
                        consecutiveLeadingZeroChunks = 0
                        if (chunkPeak > peakAbs) {
                            peakAbs = chunkPeak
                        }
                    }

                    val silencedNow = if (chunkPeak == 0 && !seenNonZeroAudio) {
                        isRecordSilenced(currentRecord).also { if (it) everSilenced = true }
                    } else {
                        false
                    }

                    // If the active source is silenced or stuck emitting continuous bit-exact zeros
                    // right at session start, seamlessly switch to the alternate AudioSource once.
                    val shouldTryFallback = !seenNonZeroAudio && !didFallback && (
                        (silencedNow && consecutiveLeadingZeroChunks >= SILENCED_FALLBACK_CHUNKS) ||
                            consecutiveLeadingZeroChunks >= ZERO_STREAM_FALLBACK_CHUNKS
                        )
                    if (shouldTryFallback) {
                        val nextSource = alternateSource(currentSource)
                        diagnosticSink.warn(
                            "AUDIO",
                            "source=${sourceName(currentSource)} yielded $consecutiveLeadingZeroChunks zero chunks " +
                                "(silenced=$silencedNow); switching to ${sourceName(nextSource)}",
                        )
                        didFallback = true
                        val replacement = trySwitchSource(
                            oldRecord = currentRecord,
                            nextSource = nextSource,
                            bufferBytes = bufferBytes,
                        )
                        if (replacement != null) {
                            currentRecord = replacement
                            currentSource = nextSource
                            consecutiveLeadingZeroChunks = 0
                            continue
                        }
                        if (recording.get()) {
                            onError("Microphone silent on both audio sources.")
                        }
                        break
                    }

                    val chunk = if (read == buf.size) buf.copyOf() else buf.copyOf(read)
                    onChunk(chunk)
                } else if (read == 0) {
                    readZeros++
                    if (recording.get()) {
                        runCatching { Thread.sleep(5L) }
                    }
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
            synchronized(recordSwapLock) {
                if (activeRecordRef === currentRecord) {
                    activeRecordRef = null
                }
            }
            runCatching { currentRecord.stop() }
            runCatching { currentRecord.release() }

            val peakNorm = String.format(Locale.US, "%.4f", peakAbs / 32768.0f)
            val summary = "mic stop source=${sourceName(currentSource)} chunks=$chunks samples=$totalSamples " +
                "peak=$peakNorm zeroChunks=$zeroChunks leadingZeros=$leadingZeroChunks readZeros=$readZeros " +
                "silenced=$everSilenced fallback=$didFallback"
            if (chunks == 0 || peakAbs == 0) {
                diagnosticSink.warn("AUDIO", summary)
            } else {
                diagnosticSink.info("AUDIO", summary)
            }
        }
    }

    private fun trySwitchSource(
        oldRecord: AudioRecord,
        nextSource: Int,
        bufferBytes: Int,
    ): AudioRecord? {
        runCatching { oldRecord.stop() }
        runCatching { oldRecord.release() }
        synchronized(recordSwapLock) {
            if (activeRecordRef === oldRecord) {
                activeRecordRef = null
            }
            if (!recording.get()) return null
            val replacement = openAndStartRecord(nextSource, bufferBytes) ?: return null
            activeRecordRef = replacement
            return replacement
        }
    }

    private fun isRecordSilenced(record: AudioRecord): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            record.activeRecordingConfiguration?.isClientSilenced == true
        }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "MyboardAudioRecorder"
        private const val PRIMARY_AUDIO_SOURCE = MediaRecorder.AudioSource.MIC
        private const val FALLBACK_AUDIO_SOURCE = MediaRecorder.AudioSource.VOICE_RECOGNITION
        private const val STOP_JOIN_TIMEOUT_MS = 1_000L
        /** Switch quickly (~192 ms) if Android explicitly marks the active recording silenced. */
        private const val SILENCED_FALLBACK_CHUNKS = 6
        /** Switch after ~512 ms of continuous bit-exact digital silence on startup. */
        private const val ZERO_STREAM_FALLBACK_CHUNKS = 16

        /** 32 ms at 16 kHz = 512 samples (1024 bytes PCM16; matches Silero VAD window size). */
        const val CHUNK_SAMPLES = 512

        private fun alternateSource(source: Int): Int =
            if (source == PRIMARY_AUDIO_SOURCE) FALLBACK_AUDIO_SOURCE else PRIMARY_AUDIO_SOURCE

        private fun sourceName(source: Int): String = when (source) {
            MediaRecorder.AudioSource.MIC -> "MIC"
            MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
            else -> source.toString()
        }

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
    }
}
