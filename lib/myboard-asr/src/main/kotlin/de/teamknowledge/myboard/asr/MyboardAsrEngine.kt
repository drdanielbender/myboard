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

import android.content.res.AssetManager
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File

/**
 * Native `sherpa-onnx` ASR + Silero VAD execution engine hosted inside [MyboardAsrService] (`:ml`).
 *
 * All public methods are expected to be called sequentially from a single worker thread.
 */
class MyboardAsrEngine(
    private val assetManager: AssetManager,
    private val diagnosticReporter: (level: Char, tag: String, message: String) -> Unit = { _, _, _ -> },
) {
    interface Listener {
        fun onPartialResult(text: String)
        fun onUtteranceResult(text: String, startSample: Long, sampleCount: Long)
        fun onSessionFinished()
        fun onSpeechStateChanged(speechDetected: Boolean)
        fun onError(message: String)
    }

    private var offlineRecognizer: OfflineRecognizer? = null
    private var onlineRecognizer: OnlineRecognizer? = null
    private var onlineStream: OnlineStream? = null
    private var vad: Vad? = null

    private var activeSpec: AsrBundleSpec? = null
    private var activeThreads: Int = DEFAULT_THREADS
    private var activeLanguageHint: String = ""
    private var sessionActive: Boolean = false
    private var lastSpeechDetected: Boolean = false
    private var lastOnlinePartial: String = ""
    private var sessionSamplesAccepted: Long = 0L
    private var onlineUtteranceStartSample: Long = 0L
    private var lastDecodedEndSample: Long = 0L
    private var sessionAudioPeak: Float = 0f
    private var sessionAudioSumSq: Double = 0.0
    private var sessionVadSegments: Int = 0
    private var sessionSpeechOnsets: Int = 0
    private var sessionEmittedUtterances: Int = 0
    private var sessionEmptyDecodes: Int = 0
    private var loggedDroppedInactiveChunk: Boolean = false
    private val recentAudio = SessionAudioHistory(MAX_HISTORY_SAMPLES)

    @Volatile
    var isLoaded: Boolean = false
        private set

    @Volatile
    var lastError: String? = null
        private set

    private fun diag(level: Char, message: String) {
        runCatching { diagnosticReporter(level, "ASR", message) }
    }

    fun loadModel(
        bundleDir: String,
        numThreads: Int = DEFAULT_THREADS,
        vadThreshold: Float = DEFAULT_VAD_THRESHOLD,
        vadMinSilenceSec: Float = DEFAULT_VAD_MIN_SILENCE_SEC,
        vadMaxSpeechSec: Float = DEFAULT_VAD_MAX_SPEECH_SEC,
        languageHint: String = "",
    ): Boolean {
        val clampedThreads = numThreads.coerceIn(1, 6)
        val clampedThreshold = vadThreshold.coerceIn(0.1f, 0.95f)
        val clampedMinSilence = vadMinSilenceSec.coerceIn(0.2f, 2.5f)
        val clampedMaxSpeech = vadMaxSpeechSec.coerceIn(5.0f, 30.0f)

        val inspection = AsrModelInspector.inspect(File(bundleDir))
        val spec = when (inspection) {
            is AsrModelInspector.InspectionResult.Valid -> inspection.spec
            is AsrModelInspector.InspectionResult.Invalid -> {
                val reason = "Invalid ASR bundle: ${inspection.reason}"
                lastError = reason
                Log.e(TAG, "Invalid ASR bundle at $bundleDir: ${inspection.reason}")
                diag('E', "load invalid bundle=${File(bundleDir).name} reason=${inspection.reason}")
                return false
            }
        }

        unloadModel()
        lastError = null

        return try {
            val startMs = System.currentTimeMillis()
            if (spec.isStreaming) {
                onlineRecognizer = createOnlineRecognizer(spec, clampedThreads)
            } else {
                offlineRecognizer = createOfflineRecognizer(spec, clampedThreads, languageHint)
                vad = createSileroVad(
                    threshold = clampedThreshold,
                    minSilenceSec = clampedMinSilence,
                    maxSpeechSec = clampedMaxSpeech,
                )
            }
            activeSpec = spec
            activeThreads = clampedThreads
            activeLanguageHint = languageHint
            isLoaded = true
            val elapsedMs = System.currentTimeMillis() - startMs
            Log.i(TAG, "Loaded ASR bundle '${spec.bundleName}' (${spec.summaryLabel}) in ${elapsedMs}ms (threads=$clampedThreads)")
            diag('I', "load ok bundle=${spec.bundleName} family=${spec.family.name} ms=$elapsedMs threads=$clampedThreads vadMinSil=${clampedMinSilence}s")
            true
        } catch (t: Throwable) {
            val detail = t.message?.take(120) ?: t.javaClass.simpleName
            lastError = "ASR load failed: $detail"
            Log.e(TAG, "Failed to load ASR bundle at $bundleDir", t)
            diag('E', "load failed bundle=${spec.bundleName} err=${t.javaClass.simpleName}: $detail")
            unloadModel()
            false
        }
    }

    fun unloadModel() {
        cancelSession()
        runCatching { vad?.release() }
        vad = null
        runCatching { offlineRecognizer?.release() }
        offlineRecognizer = null
        runCatching { onlineRecognizer?.release() }
        onlineRecognizer = null
        activeSpec = null
        isLoaded = false
    }

    fun getModelInfoRaw(): String {
        val spec = activeSpec
        if (!isLoaded || spec == null) {
            return AsrModelMetadata.Unloaded.serialize()
        }
        return AsrModelMetadata(
            loaded = true,
            bundleName = spec.bundleName,
            familyName = spec.family.displayName,
            quantizationTag = spec.quantizationTag,
            numThreads = activeThreads,
            isStreaming = spec.isStreaming,
        ).serialize()
    }

    fun startSession(clearPrevious: Boolean): Boolean {
        if (!isLoaded) {
            lastError = "ASR model is not loaded"
            diag('W', "startSession rejected: model not loaded")
            return false
        }
        if (clearPrevious || sessionActive) {
            resetSessionBuffers()
        }
        sessionActive = true
        lastSpeechDetected = false
        lastOnlinePartial = ""
        sessionSamplesAccepted = 0L
        onlineUtteranceStartSample = 0L
        lastDecodedEndSample = 0L
        sessionAudioPeak = 0f
        sessionAudioSumSq = 0.0
        sessionVadSegments = 0
        sessionSpeechOnsets = 0
        sessionEmittedUtterances = 0
        sessionEmptyDecodes = 0
        loggedDroppedInactiveChunk = false
        recentAudio.clear()

        val online = onlineRecognizer
        if (online != null) {
            onlineStream = online.createStream()
        }
        diag('I', "session start bundle=${activeSpec?.bundleName ?: "unknown"} streaming=${online != null}")
        return true
    }

    fun acceptAudioPcm16Le(pcm16Le: ByteArray, listener: Listener) {
        if (!isLoaded || !sessionActive || pcm16Le.size < 2) {
            if (!loggedDroppedInactiveChunk && pcm16Le.size >= 2) {
                loggedDroppedInactiveChunk = true
                diag('W', "audio chunk dropped loaded=$isLoaded sessionActive=$sessionActive bytes=${pcm16Le.size}")
            }
            return
        }

        val floats = pcm16LeToFloat(pcm16Le)
        try {
            for (v in floats) {
                val absV = kotlin.math.abs(v)
                if (absV > sessionAudioPeak) sessionAudioPeak = absV
                sessionAudioSumSq += v.toDouble() * v.toDouble()
            }
            val online = onlineRecognizer
            val stream = onlineStream
            if (online != null && stream != null) {
                processOnlineChunk(online, stream, floats, listener)
            } else {
                val activeVad = vad ?: return
                val offline = offlineRecognizer ?: return
                recentAudio.append(floats)
                processOfflineVadChunk(activeVad, offline, floats, listener)
            }
            sessionSamplesAccepted += floats.size
        } catch (t: Throwable) {
            val detail = t.message?.take(120) ?: t.javaClass.simpleName
            lastError = "ASR processing error: $detail"
            Log.e(TAG, "ASR audio chunk processing failed", t)
            diag('E', "chunk failed err=${t.javaClass.simpleName}: $detail")
            listener.onError(t.message ?: "ASR processing error")
        } finally {
            // Zero transient audio samples immediately after feeding to recognizer/VAD.
            floats.fill(0f)
        }
    }

    fun finishSession(listener: Listener) {
        if (!isLoaded || !sessionActive) {
            diag('W', "finishSession while inactive loaded=$isLoaded sessionActive=$sessionActive")
            resetSessionBuffers()
            listener.onSessionFinished()
            return
        }
        try {
            val online = onlineRecognizer
            val stream = onlineStream
            if (online != null && stream != null) {
                stream.inputFinished()
                while (online.isReady(stream)) {
                    online.decode(stream)
                }
                val finalText = online.getResult(stream).text.trim()
                if (finalText.isNotEmpty()) {
                    val sampleCount = (sessionSamplesAccepted - onlineUtteranceStartSample).coerceAtLeast(0L)
                    sessionEmittedUtterances++
                    listener.onUtteranceResult(finalText, onlineUtteranceStartSample, sampleCount)
                } else {
                    sessionEmptyDecodes++
                }
            } else {
                val activeVad = vad
                val offline = offlineRecognizer
                if (activeVad != null && offline != null) {
                    activeVad.flush()
                    drainVadSegments(activeVad, offline, listener)
                    decodeUncoveredTailIfAudible(offline, listener)
                }
            }
            if (lastSpeechDetected) {
                lastSpeechDetected = false
                listener.onSpeechStateChanged(false)
            }
            val durMs = sessionSamplesAccepted * 1000L / SAMPLE_RATE
            val sessionRms = if (sessionSamplesAccepted > 0L) {
                kotlin.math.sqrt(sessionAudioSumSq / sessionSamplesAccepted).toFloat()
            } else {
                0f
            }
            val summaryLevel = if (sessionEmittedUtterances == 0) 'W' else 'I'
            diag(
                summaryLevel,
                "finish durMs=$durMs samples=$sessionSamplesAccepted peak=${formatFloat(sessionAudioPeak)} " +
                    "rms=${formatFloat(sessionRms)} vadSegs=$sessionVadSegments speechOnsets=$sessionSpeechOnsets " +
                    "emitted=$sessionEmittedUtterances emptyDecodes=$sessionEmptyDecodes",
            )
        } catch (t: Throwable) {
            val detail = t.message?.take(120) ?: t.javaClass.simpleName
            lastError = "ASR finalization error: $detail"
            Log.e(TAG, "ASR finishSession failed", t)
            diag('E', "finishSession failed err=${t.javaClass.simpleName}: $detail")
            listener.onError(t.message ?: "ASR finalization error")
        } finally {
            resetSessionBuffers()
            listener.onSessionFinished()
        }
    }

    fun cancelSession() {
        if (sessionActive) {
            val durMs = sessionSamplesAccepted * 1000L / SAMPLE_RATE
            diag('I', "cancel durMs=$durMs samples=$sessionSamplesAccepted emitted=$sessionEmittedUtterances")
        }
        resetSessionBuffers()
    }

    private fun resetSessionBuffers() {
        sessionActive = false
        lastSpeechDetected = false
        lastOnlinePartial = ""
        sessionSamplesAccepted = 0L
        onlineUtteranceStartSample = 0L
        lastDecodedEndSample = 0L
        recentAudio.clear()
        runCatching { vad?.clear() }
        runCatching { vad?.reset() }
        runCatching { onlineStream?.release() }
        onlineStream = null
    }

    private fun processOfflineVadChunk(
        activeVad: Vad,
        offline: OfflineRecognizer,
        floats: FloatArray,
        listener: Listener,
    ) {
        activeVad.acceptWaveform(floats)
        val speaking = activeVad.isSpeechDetected()
        if (speaking != lastSpeechDetected) {
            lastSpeechDetected = speaking
            if (speaking) {
                sessionSpeechOnsets++
            }
            listener.onSpeechStateChanged(speaking)
        }
        drainVadSegments(activeVad, offline, listener)
    }

    private fun drainVadSegments(
        activeVad: Vad,
        offline: OfflineRecognizer,
        listener: Listener,
    ) {
        while (!activeVad.empty()) {
            val segment = activeVad.front()
            activeVad.pop()
            val segmentSamples = segment.samples
            if (segmentSamples.isEmpty()) continue
            sessionVadSegments++
            val rawStart = segment.start
            val rawEnd = rawStart + segmentSamples.size.toLong()
            val expandedStart = maxOf(0L, lastDecodedEndSample, rawStart - PRE_ROLL_SAMPLES)
            val expandedEnd = maxOf(rawEnd, minOf(recentAudio.totalSamples, rawEnd + POST_ROLL_SAMPLES))
            val historySlice = recentAudio.slice(expandedStart, expandedEnd)
            val effectiveSamples = if (historySlice.size >= segmentSamples.size) historySlice else segmentSamples
            val rawPeak = maxAbs(effectiveSamples)
            val rawRms = computeRms(effectiveSamples)
            val prepared = prepareOfflineSamples(
                rawSamples = effectiveSamples,
                leadingPadSamples = LEADING_SILENCE_PAD_SAMPLES,
                trailingPadSamples = TRAILING_SILENCE_PAD_SAMPLES,
            )
            val text = decodeOfflineSegment(offline, prepared, source = "vad", rawPeak = rawPeak, rawRms = rawRms)
            // Zero decoded audio buffers immediately for privacy.
            prepared.fill(0f)
            historySlice.fill(0f)
            segmentSamples.fill(0f)
            lastDecodedEndSample = maxOf(lastDecodedEndSample, expandedEnd)
            if (text.isNotEmpty()) {
                sessionEmittedUtterances++
                listener.onUtteranceResult(text, expandedStart, (expandedEnd - expandedStart).coerceAtLeast(1L))
            } else {
                sessionEmptyDecodes++
            }
        }
    }

    /**
     * Fallback on `finishSession()`: if the user spoke briefly and tapped Stop before Silero VAD
     * crossed its onset threshold, decode the remaining genuinely audible tail so short words
     * are never silently dropped — while ignoring quiet ambient room noise after prior utterances.
     */
    private fun decodeUncoveredTailIfAudible(
        offline: OfflineRecognizer,
        listener: Listener,
    ) {
        val tailStart = lastDecodedEndSample
        val tailEnd = recentAudio.totalSamples
        val tailLen = tailEnd - tailStart
        if (tailLen < MIN_TAIL_FALLBACK_SAMPLES) {
            if (sessionEmittedUtterances == 0) {
                diag('I', "tail_skip reason=too_short tailSamples=$tailLen min=$MIN_TAIL_FALLBACK_SAMPLES")
            }
            return
        }
        // Avoid decoding long stretches of room noise after a prior VAD utterance already finished.
        if (lastDecodedEndSample > 0L && tailLen > MAX_POST_UTTERANCE_TAIL_SAMPLES) {
            diag('I', "tail_skip reason=post_utterance_too_long tailSamples=$tailLen")
            return
        }

        val expandedStart = maxOf(0L, lastDecodedEndSample, tailStart - PRE_ROLL_SAMPLES)
        val slice = recentAudio.slice(expandedStart, tailEnd)
        if (slice.isEmpty()) return
        val rms = computeRms(slice)
        val peak = maxAbs(slice)
        if (rms < TAIL_FALLBACK_MIN_RMS) {
            if (sessionEmittedUtterances == 0) {
                diag('W', "tail_skip reason=below_rms tailSamples=$tailLen rms=${formatFloat(rms)} peak=${formatFloat(peak)} minRms=$TAIL_FALLBACK_MIN_RMS")
            }
            slice.fill(0f)
            return
        }
        val prepared = prepareOfflineSamples(
            rawSamples = slice,
            leadingPadSamples = LEADING_SILENCE_PAD_SAMPLES,
            trailingPadSamples = TRAILING_SILENCE_PAD_SAMPLES,
        )
        val text = decodeOfflineSegment(offline, prepared, source = "tail", rawPeak = peak, rawRms = rms)
        prepared.fill(0f)
        slice.fill(0f)
        lastDecodedEndSample = tailEnd
        if (text.isNotEmpty()) {
            sessionEmittedUtterances++
            listener.onUtteranceResult(text, expandedStart, (tailEnd - expandedStart).coerceAtLeast(1L))
        } else {
            sessionEmptyDecodes++
        }
    }

    private fun decodeOfflineSegment(
        offline: OfflineRecognizer,
        samples: FloatArray,
        source: String,
        rawPeak: Float,
        rawRms: Float,
    ): String {
        val startMs = System.currentTimeMillis()
        val stream = offline.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            offline.decode(stream)
            val text = offline.getResult(stream).text.trim()
            val elapsedMs = System.currentTimeMillis() - startMs
            val audioMs = samples.size * 1000 / SAMPLE_RATE
            Log.i(TAG, "Decoded ${audioMs}ms audio in ${elapsedMs}ms (${text.length} chars)")
            diag(
                if (text.isEmpty()) 'W' else 'I',
                "decode src=$source audioMs=$audioMs elapsedMs=$elapsedMs chars=${text.length} peak=${formatFloat(rawPeak)} rms=${formatFloat(rawRms)}",
            )
            text
        } finally {
            stream.release()
        }
    }

    private fun processOnlineChunk(
        online: OnlineRecognizer,
        stream: OnlineStream,
        floats: FloatArray,
        listener: Listener,
    ) {
        stream.acceptWaveform(floats, SAMPLE_RATE)
        while (online.isReady(stream)) {
            online.decode(stream)
        }
        val text = online.getResult(stream).text.trim()
        if (text != lastOnlinePartial && text.isNotEmpty()) {
            lastOnlinePartial = text
            listener.onPartialResult(text)
        }
        if (online.isEndpoint(stream)) {
            if (text.isNotEmpty()) {
                val sampleCount = (sessionSamplesAccepted + floats.size - onlineUtteranceStartSample).coerceAtLeast(0L)
                sessionEmittedUtterances++
                listener.onUtteranceResult(text, onlineUtteranceStartSample, sampleCount)
            } else {
                sessionEmptyDecodes++
            }
            online.reset(stream)
            lastOnlinePartial = ""
            onlineUtteranceStartSample = sessionSamplesAccepted + floats.size
        }
    }

    private fun createSileroVad(
        threshold: Float,
        minSilenceSec: Float,
        maxSpeechSec: Float,
    ): Vad {
        val sileroConfig = SileroVadModelConfig(
            model = SILERO_VAD_ASSET_PATH,
            threshold = threshold,
            minSilenceDuration = minSilenceSec,
            minSpeechDuration = DEFAULT_VAD_MIN_SPEECH_SEC,
            windowSize = VAD_WINDOW_SIZE,
            maxSpeechDuration = maxSpeechSec,
        )
        val vadConfig = VadModelConfig(
            sileroVadModelConfig = sileroConfig,
            sampleRate = SAMPLE_RATE,
            numThreads = 1,
            provider = "cpu",
            debug = false,
        )
        return Vad(assetManager = assetManager, config = vadConfig)
    }

    private fun createOfflineRecognizer(
        spec: AsrBundleSpec,
        numThreads: Int,
        languageHint: String,
    ): OfflineRecognizer {
        val modelConfig = when (spec.family) {
            AsrModelFamily.NEMO_TRANSDUCER -> OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = spec.encoderPath,
                    decoder = spec.decoderPath,
                    joiner = spec.joinerPath,
                ),
                tokens = spec.tokensPath,
                numThreads = numThreads,
                debug = false,
                provider = "cpu",
                modelType = "nemo_transducer",
            )
            AsrModelFamily.OFFLINE_TRANSDUCER -> OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = spec.encoderPath,
                    decoder = spec.decoderPath,
                    joiner = spec.joinerPath,
                ),
                tokens = spec.tokensPath,
                numThreads = numThreads,
                debug = false,
                provider = "cpu",
                modelType = "transducer",
            )
            AsrModelFamily.WHISPER -> OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = spec.encoderPath,
                    decoder = spec.decoderPath,
                    language = normalizeLanguageHint(languageHint),
                    task = "transcribe",
                ),
                tokens = spec.tokensPath,
                numThreads = numThreads,
                debug = false,
                provider = "cpu",
                modelType = "whisper",
            )
            AsrModelFamily.MOONSHINE -> OfflineModelConfig(
                moonshine = OfflineMoonshineModelConfig(
                    preprocessor = spec.preprocessorPath,
                    encoder = spec.encoderPath,
                    uncachedDecoder = spec.uncachedDecoderPath,
                    cachedDecoder = spec.cachedDecoderPath,
                    mergedDecoder = spec.mergedDecoderPath,
                ),
                tokens = spec.tokensPath,
                numThreads = numThreads,
                debug = false,
                provider = "cpu",
                modelType = "moonshine",
            )
            AsrModelFamily.SENSE_VOICE -> OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = spec.singleModelPath,
                    language = normalizeLanguageHint(languageHint).ifEmpty { "auto" },
                    useInverseTextNormalization = true,
                ),
                tokens = spec.tokensPath,
                numThreads = numThreads,
                debug = false,
                provider = "cpu",
                modelType = "sense_voice",
            )
            AsrModelFamily.NEMO_CTC -> OfflineModelConfig(
                nemo = OfflineNemoEncDecCtcModelConfig(
                    model = spec.singleModelPath,
                ),
                tokens = spec.tokensPath,
                numThreads = numThreads,
                debug = false,
                provider = "cpu",
                modelType = "nemo_ctc",
            )
            AsrModelFamily.ONLINE_TRANSDUCER -> error("Online model passed to createOfflineRecognizer")
        }

        val recognizerConfig = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = modelConfig,
            decodingMethod = "greedy_search",
        )
        return OfflineRecognizer(assetManager = null, config = recognizerConfig)
    }

    private fun createOnlineRecognizer(
        spec: AsrBundleSpec,
        numThreads: Int,
    ): OnlineRecognizer {
        val modelConfig = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                encoder = spec.encoderPath,
                decoder = spec.decoderPath,
                joiner = spec.joinerPath,
            ),
            tokens = spec.tokensPath,
            numThreads = numThreads,
            debug = false,
            provider = "cpu",
        )
        val recognizerConfig = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = modelConfig,
            enableEndpoint = true,
            decodingMethod = "greedy_search",
        )
        return OnlineRecognizer(assetManager = null, config = recognizerConfig)
    }

    companion object {
        private const val TAG = "MyboardAsrEngine"
        const val SAMPLE_RATE = 16_000
        const val DEFAULT_THREADS = 2
        const val DEFAULT_VAD_THRESHOLD = 0.28f
        const val DEFAULT_VAD_MIN_SILENCE_SEC = 0.35f
        const val DEFAULT_VAD_MIN_SPEECH_SEC = 0.08f
        const val DEFAULT_VAD_MAX_SPEECH_SEC = 20.0f
        const val VAD_WINDOW_SIZE = 512
        const val SILERO_VAD_ASSET_PATH = "myboard/vad/silero_vad.onnx"

        /** Pre-roll real mic audio included before VAD onset so soft initial words are never clipped. */
        internal const val PRE_ROLL_SAMPLES = SAMPLE_RATE / 2 // 500 ms
        /** Real trailing audio margin included after VAD segment end when available. */
        internal const val POST_ROLL_SAMPLES = SAMPLE_RATE / 5 // 200 ms
        /** Clean silence boundary padding for Parakeet FastConformer's 8x subsampling receptive field. */
        internal const val LEADING_SILENCE_PAD_SAMPLES = SAMPLE_RATE / 5 // 200 ms
        internal const val TRAILING_SILENCE_PAD_SAMPLES = SAMPLE_RATE / 5 // 200 ms
        private const val MAX_HISTORY_SAMPLES = SAMPLE_RATE * 25 // 25 s bounded ring (~1.6 MB)
        private const val MIN_TAIL_FALLBACK_SAMPLES = SAMPLE_RATE / 6 // ~166 ms
        private const val MAX_POST_UTTERANCE_TAIL_SAMPLES = SAMPLE_RATE * 4 // 4 s max post-utterance tail
        private const val TAIL_FALLBACK_MIN_RMS = 0.012f
        private const val NORMALIZE_MIN_PEAK = 0.005f
        private const val NORMALIZE_TARGET_PEAK = 0.25f
        private const val NORMALIZE_MAX_GAIN = 6.0f

        internal fun computeRms(samples: FloatArray): Float {
            if (samples.isEmpty()) return 0f
            var sumSq = 0.0
            for (v in samples) {
                sumSq += v.toDouble() * v.toDouble()
            }
            return kotlin.math.sqrt(sumSq / samples.size).toFloat()
        }

        internal fun maxAbs(samples: FloatArray): Float {
            var peak = 0f
            for (v in samples) {
                val a = kotlin.math.abs(v)
                if (a > peak) peak = a
            }
            return peak
        }

        /**
         * Adds clean leading/trailing silence padding and normalizes quiet Android microphone
         * capture (without distorting loud speech) so Parakeet recognizes soft initial syllables.
         */
        internal fun prepareOfflineSamples(
            rawSamples: FloatArray,
            leadingPadSamples: Int = LEADING_SILENCE_PAD_SAMPLES,
            trailingPadSamples: Int = TRAILING_SILENCE_PAD_SAMPLES,
        ): FloatArray {
            val padStart = leadingPadSamples.coerceAtLeast(0)
            val padEnd = trailingPadSamples.coerceAtLeast(0)
            val out = FloatArray(padStart + rawSamples.size + padEnd)
            val peak = maxAbs(rawSamples)
            val gain = if (peak > NORMALIZE_MIN_PEAK && peak < NORMALIZE_TARGET_PEAK) {
                (NORMALIZE_TARGET_PEAK / peak).coerceAtMost(NORMALIZE_MAX_GAIN)
            } else {
                1.0f
            }
            for (i in rawSamples.indices) {
                out[padStart + i] = (rawSamples[i] * gain).coerceIn(-1.0f, 1.0f)
            }
            return out
        }

        internal fun pcm16LeToFloat(pcm16Le: ByteArray): FloatArray {
            val sampleCount = pcm16Le.size / 2
            val out = FloatArray(sampleCount)
            for (i in 0 until sampleCount) {
                val lo = pcm16Le[i * 2].toInt() and 0xFF
                val hi = pcm16Le[i * 2 + 1].toInt()
                val sample = ((hi shl 8) or lo).toShort()
                out[i] = sample / 32768.0f
            }
            return out
        }

        internal fun shortsToPcm16Le(samples: ShortArray): ByteArray {
            val out = ByteArray(samples.size * 2)
            for (i in samples.indices) {
                val v = samples[i].toInt()
                out[i * 2] = (v and 0xFF).toByte()
                out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
            }
            return out
        }

        internal fun normalizeLanguageHint(raw: String): String {
            val cleaned = raw.trim().lowercase()
            return if (cleaned.isEmpty() || cleaned == "auto") "" else cleaned
        }

        private fun formatFloat(value: Float): String =
            String.format(java.util.Locale.US, "%.4f", value)
    }
}
