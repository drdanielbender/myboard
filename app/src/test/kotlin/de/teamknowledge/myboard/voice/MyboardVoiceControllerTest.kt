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

import de.teamknowledge.myboard.asr.AsrBundleSpec
import de.teamknowledge.myboard.asr.AsrModelFamily
import de.teamknowledge.myboard.asr.AsrModelMetadata
import de.teamknowledge.myboard.asr.AsrServiceStatus
import de.teamknowledge.myboard.asr.MyboardAsrBackend
import de.teamknowledge.myboard.asr.MyboardAsrEventListener
import de.teamknowledge.myboard.diagnostics.DiagnosticLevel
import de.teamknowledge.myboard.diagnostics.MyboardDiagnosticSink
import de.teamknowledge.myboard.llm.MlServiceStatus
import de.teamknowledge.myboard.llm.ModelMetadata
import de.teamknowledge.myboard.llm.MyboardLlmBackend
import de.teamknowledge.myboard.llm.NextWordPrediction
import de.teamknowledge.myboard.ml.MlResidencyPolicy
import de.teamknowledge.myboard.ml.MyboardMlResidencyCoordinator
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MyboardVoiceControllerTest {
    private val testBundle = AsrBundleSpec(
        bundleDir = "/tmp/parakeet-ultra-int4",
        bundleName = "parakeet-ultra-int4",
        family = AsrModelFamily.NEMO_TRANSDUCER,
        tokensPath = "/tmp/parakeet-ultra-int4/tokens.txt",
        encoderPath = "/tmp/parakeet-ultra-int4/encoder.int4.onnx",
        decoderPath = "/tmp/parakeet-ultra-int4/decoder.int8.onnx",
        joinerPath = "/tmp/parakeet-ultra-int4/joiner.int8.onnx",
        quantizationTag = "INT4",
    )

    private class FakeAudioSource : MyboardAudioSource {
        override var isRecording: Boolean = false
        var startCount = 0
        var stopCount = 0
        private var chunkCb: ((ShortArray) -> Unit)? = null

        override fun start(onChunk: (ShortArray) -> Unit, onError: (String) -> Unit): Boolean {
            isRecording = true
            startCount++
            chunkCb = onChunk
            return true
        }

        override fun stop() {
            isRecording = false
            stopCount++
            chunkCb = null
        }

        fun emitChunk(samples: ShortArray) {
            chunkCb?.invoke(samples)
        }
    }

    private class FakeAsrBackend : MyboardAsrBackend {
        private val _status = MutableStateFlow(AsrServiceStatus.IDLE_UNLOADED)
        override val statusFlow: StateFlow<AsrServiceStatus> = _status
        override val modelInfoFlow: StateFlow<AsrModelMetadata> = MutableStateFlow(AsrModelMetadata.Unloaded)
        var listener: MyboardAsrEventListener? = null
        var loadGate: CompletableDeferred<Boolean>? = null
        override var lastError: String? = null
        val receivedChunks = mutableListOf<ShortArray>()
        var finishCalls = 0
        var cancelCalls = 0

        override fun isReady(): Boolean = _status.value == AsrServiceStatus.READY
        override fun setEventListener(listener: MyboardAsrEventListener?) { this.listener = listener }

        override suspend fun ensureModelLoaded(
            bundleDir: String,
            numThreads: Int,
            vadThreshold: Float,
            vadMinSilenceSec: Float,
            vadMaxSpeechSec: Float,
            languageHint: String,
        ): Boolean {
            _status.value = AsrServiceStatus.LOADING
            val ok = loadGate?.await() ?: true
            _status.value = if (ok) AsrServiceStatus.READY else AsrServiceStatus.ERROR
            return ok
        }

        override suspend fun startSession(clearPrevious: Boolean): Boolean = true

        override fun acceptAudioPcm16(samples: ShortArray): Boolean {
            receivedChunks.add(samples.copyOf())
            return true
        }

        override fun finishSession() { finishCalls++ }
        override fun cancelSession() { cancelCalls++ }
        override fun notifyIdle(unloadDelayMs: Long) {}
        override fun cancelIdleUnload() {}
        override fun unloadModel() { _status.value = AsrServiceStatus.IDLE_UNLOADED }
    }

    private class FakeLlm : MyboardLlmBackend {
        override val statusFlow: StateFlow<MlServiceStatus> = MutableStateFlow(MlServiceStatus.READY)
        override val modelInfoFlow: StateFlow<ModelMetadata> = MutableStateFlow(ModelMetadata.Unloaded)
        var unloadCalls = 0
        override fun isReady(): Boolean = true
        override suspend fun ensureModelLoaded(modelPath: String, nCtx: Int, nThreads: Int, useMmap: Boolean) = true
        override suspend fun predictNextWords(contextUtf8: String, maxWords: Int, maxSubwordsPerWord: Int) = emptyList<NextWordPrediction>()
        override suspend fun predictPrefixWords(contextBeforeWordUtf8: String, prefixUtf8: String, maxWords: Int, maxSubwordsPerWord: Int) = emptyList<NextWordPrediction>()
        override suspend fun scoreCandidates(contextBeforeWordUtf8: String, candidates: List<String>) = null
        override fun clearKvCache() {}
        override fun notifyIdle(unloadDelayMs: Long) {}
        override fun cancelIdleUnload() {}
        override fun unloadModel() { unloadCalls++ }
    }

    private class RecordingDiagnosticSink : MyboardDiagnosticSink {
        val records = mutableListOf<Triple<DiagnosticLevel, String, String>>()
        override fun record(level: DiagnosticLevel, tag: String, message: String) {
            records.add(Triple(level, tag, message))
        }
    }

    private class FakeEditor(
        initial: String = "",
        var allowCommit: Boolean = true,
    ) : MyboardVoiceEditorBridge {
        val text = StringBuilder(initial)
        override fun getTextBeforeCursor(): CharSequence = text.toString()
        override fun getCursorOffset(): Int = text.length
        override fun commitVoiceText(text: String): Boolean {
            if (!allowCommit) return false
            this.text.append(text)
            return true
        }
        override fun undoVoiceText(charsToDelete: Int): Boolean {
            if (charsToDelete > text.length) return false
            text.delete(text.length - charsToDelete, text.length)
            return true
        }
    }

    @Test
    fun `buffers audio captured during concurrent sherpa-onnx load and drains in exact order`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val asr = FakeAsrBackend().apply { loadGate = CompletableDeferred() }
        val llm = FakeLlm()
        val audio = FakeAudioSource()
        val editor = FakeEditor("Hello")
        val residency = MyboardMlResidencyCoordinator(
            llmBackend = llm,
            asrBackend = asr,
            totalRamBytes = 4L * 1024 * 1024 * 1024,
            policyProvider = { MlResidencyPolicy.AUTO },
        )
        val controller = MyboardVoiceController(
            asrBackend = asr,
            audioSource = audio,
            residencyCoordinator = residency,
            configProvider = {
                MyboardVoiceRuntimeConfig(
                    enabled = true,
                    activeBundle = testBundle,
                    autoStopSilenceSeconds = 0,
                )
            },
            hasMicPermission = { true },
            requestMicPermission = {},
            openVoiceSettings = {},
            dispatcher = dispatcher,
        )
        controller.attachEditorBridge(editor)

        // Start recording -> mic opens immediately while model is still loading.
        controller.toggleDictation(isPasswordField = false, isIncognitoMode = false) shouldBe VoiceToggleResult.HANDLED
        audio.isRecording.shouldBeTrue()
        val loadingState = controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Active>()
        loadingState.isLoadingModel.shouldBeTrue()

        // Speak 2 chunks BEFORE sherpa-onnx finishes loading.
        audio.emitChunk(shortArrayOf(100, 200, 300))
        audio.emitChunk(shortArrayOf(400, 500, 600))
        asr.receivedChunks shouldHaveSize 0

        // Complete model load -> LLM unloaded (4 GB device) and buffered audio drains in order.
        asr.loadGate!!.complete(true)
        advanceUntilIdle()

        llm.unloadCalls shouldBe 1
        asr.receivedChunks shouldHaveSize 2
        asr.receivedChunks[0].toList() shouldBe listOf<Short>(100, 200, 300)
        asr.receivedChunks[1].toList() shouldBe listOf<Short>(400, 500, 600)

        // Utterance commits with smart leading space and supports 1-tap Undo.
        asr.listener!!.onUtteranceResult("Welt!", startSample = 0L, sampleCount = 6L)
        editor.text.toString() shouldBe "Hello Welt!"
        controller.undoLastUtterance().shouldBeTrue()
        editor.text.toString() shouldBe "Hello"

        controller.cancelDictation()
        controller.uiState.value shouldBe VoiceUiState.Idle
    }

    @Test
    fun `stopping while model is still loading still drains buffered audio and calls finishSession`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val asr = FakeAsrBackend().apply { loadGate = CompletableDeferred() }
        val audio = FakeAudioSource()
        val residency = MyboardMlResidencyCoordinator(
            llmBackend = FakeLlm(),
            asrBackend = asr,
            totalRamBytes = 12L * 1024 * 1024 * 1024,
            policyProvider = { MlResidencyPolicy.AUTO },
        )
        val controller = MyboardVoiceController(
            asrBackend = asr,
            audioSource = audio,
            residencyCoordinator = residency,
            configProvider = {
                MyboardVoiceRuntimeConfig(enabled = true, activeBundle = testBundle, autoStopSilenceSeconds = 0)
            },
            hasMicPermission = { true },
            requestMicPermission = {},
            openVoiceSettings = {},
            dispatcher = dispatcher,
        )
        controller.attachEditorBridge(FakeEditor())

        controller.toggleDictation(isPasswordField = false, isIncognitoMode = false)
        audio.emitChunk(shortArrayOf(11, 22, 33))
        controller.stopDictation()
        advanceUntilIdle()
        audio.isRecording.shouldBeFalse()
        asr.finishCalls shouldBe 0

        asr.loadGate!!.complete(true)
        advanceUntilIdle()

        asr.receivedChunks shouldHaveSize 1
        asr.receivedChunks[0].toList() shouldBe listOf<Short>(11, 22, 33)
        asr.finishCalls shouldBe 1
    }

    @Test
    fun `slow finish decode after Stop still commits transcript and closes immediately on onSessionFinished`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val asr = FakeAsrBackend()
        val audio = FakeAudioSource()
        val editor = FakeEditor()
        val controller = MyboardVoiceController(
            asrBackend = asr,
            audioSource = audio,
            residencyCoordinator = MyboardMlResidencyCoordinator(
                FakeLlm(),
                asr,
                12L * 1024 * 1024 * 1024,
                { MlResidencyPolicy.AUTO },
            ),
            configProvider = {
                MyboardVoiceRuntimeConfig(enabled = true, activeBundle = testBundle, autoStopSilenceSeconds = 0)
            },
            hasMicPermission = { true },
            requestMicPermission = {},
            openVoiceSettings = {},
            dispatcher = dispatcher,
        )
        controller.attachEditorBridge(editor)

        controller.toggleDictation(isPasswordField = false, isIncognitoMode = false)
        advanceUntilIdle()
        controller.stopDictation()
        testScheduler.advanceTimeBy(5_000L) // Longer than old 3.5s premature timeout!
        testScheduler.runCurrent()

        // Late utterance at t=5s is STILL committed, and onSessionFinished closes immediately.
        asr.listener!!.onUtteranceResult("Späte Transkription.", startSample = 0L, sampleCount = 16_000L)
        editor.text.toString() shouldBe "Späte Transkription."
        asr.listener!!.onSessionFinished()
        controller.uiState.value shouldBe VoiceUiState.Idle
    }

    @Test
    fun `hard-blocks password fields and strips audio from Feature 3 hook in incognito`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val asr = FakeAsrBackend()
        val audio = FakeAudioSource()
        val editor = FakeEditor()
        val events = mutableListOf<AsrUtteranceEvent>()
        val residency = MyboardMlResidencyCoordinator(
            llmBackend = FakeLlm(),
            asrBackend = asr,
            totalRamBytes = 12L * 1024 * 1024 * 1024,
            policyProvider = { MlResidencyPolicy.AUTO },
        )
        val controller = MyboardVoiceController(
            asrBackend = asr,
            audioSource = audio,
            residencyCoordinator = residency,
            configProvider = {
                MyboardVoiceRuntimeConfig(enabled = true, activeBundle = testBundle, autoStopSilenceSeconds = 0)
            },
            hasMicPermission = { true },
            requestMicPermission = {},
            openVoiceSettings = {},
            dispatcher = dispatcher,
        )
        controller.attachEditorBridge(editor)
        controller.setUtteranceListener { events.add(it) }

        // Password field is hard-blocked; microphone never opens.
        controller.toggleDictation(isPasswordField = true, isIncognitoMode = false)
        audio.startCount shouldBe 0
        controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Blocked>()

        // Incognito allows dictation, but Feature 3 event receives empty PCM and isPrivateSession=true.
        controller.toggleDictation(isPasswordField = false, isIncognitoMode = true)
        advanceUntilIdle()
        audio.emitChunk(shortArrayOf(1, 2, 3, 4))
        asr.listener!!.onUtteranceResult("Geheim", startSample = 0L, sampleCount = 4L)
        events shouldHaveSize 1
        events[0].isPrivateSession.shouldBeTrue()
        events[0].pcm16k.size shouldBe 0
        controller.cancelDictation()
    }

    @Test
    fun `falls back to external voice when Myboard voice is disabled`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val controller = MyboardVoiceController(
            asrBackend = FakeAsrBackend(),
            audioSource = FakeAudioSource(),
            residencyCoordinator = MyboardMlResidencyCoordinator(
                FakeLlm(),
                FakeAsrBackend(),
                4L * 1024 * 1024 * 1024,
                { MlResidencyPolicy.AUTO },
            ),
            configProvider = { MyboardVoiceRuntimeConfig(enabled = false) },
            hasMicPermission = { true },
            requestMicPermission = {},
            openVoiceSettings = {},
            dispatcher = dispatcher,
        )
        controller.toggleDictation(isPasswordField = false, isIncognitoMode = false) shouldBe
            VoiceToggleResult.FALLBACK_TO_EXTERNAL_VOICE
    }

    @Test
    fun `surfaces Smartbar errors for silent mic, no speech, empty decode, timeout, and commit rejection`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val asr = FakeAsrBackend()
        val audio = FakeAudioSource()
        val editor = FakeEditor()
        val diag = RecordingDiagnosticSink()
        val controller = MyboardVoiceController(
            asrBackend = asr,
            audioSource = audio,
            residencyCoordinator = MyboardMlResidencyCoordinator(
                FakeLlm(),
                asr,
                12L * 1024 * 1024 * 1024,
                { MlResidencyPolicy.AUTO },
            ),
            configProvider = {
                MyboardVoiceRuntimeConfig(enabled = true, activeBundle = testBundle, autoStopSilenceSeconds = 0)
            },
            hasMicPermission = { true },
            requestMicPermission = {},
            openVoiceSettings = {},
            diagnosticSink = diag,
            dispatcher = dispatcher,
        )
        controller.attachEditorBridge(editor)

        // 1. All-zero mic chunks -> "Mic input silent — no audio captured"
        controller.toggleDictation(isPasswordField = false, isIncognitoMode = false)
        testScheduler.runCurrent()
        audio.emitChunk(ShortArray(1024) { 0 })
        controller.stopDictation()
        testScheduler.runCurrent()
        asr.listener!!.onSessionFinished()
        controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Error>().message shouldBe
            "Mic input silent — no audio captured"

        // 2. Non-zero but sub-threshold room noise -> "No speech detected"
        controller.toggleDictation(isPasswordField = false, isIncognitoMode = false)
        testScheduler.runCurrent()
        audio.emitChunk(ShortArray(1024) { 10 })
        controller.stopDictation()
        testScheduler.runCurrent()
        asr.listener!!.onSessionFinished()
        controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Error>().message shouldBe
            "No speech detected"

        // 3. Loud audible speech, but decoder returns 0 utterances -> "Could not transcribe speech"
        controller.toggleDictation(isPasswordField = false, isIncognitoMode = false)
        testScheduler.runCurrent()
        audio.emitChunk(ShortArray(1024) { 4000 })
        controller.stopDictation()
        testScheduler.runCurrent()
        asr.listener!!.onSessionFinished()
        controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Error>().message shouldBe
            "Could not transcribe speech"

        // 4. Finish drain timeout (20s) without onSessionFinished -> "Transcription timed out"
        controller.toggleDictation(isPasswordField = false, isIncognitoMode = false)
        testScheduler.runCurrent()
        audio.emitChunk(ShortArray(1024) { 4000 })
        controller.stopDictation()
        testScheduler.runCurrent()
        testScheduler.advanceTimeBy(20_500L)
        testScheduler.runCurrent()
        controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Error>().message shouldBe
            "Transcription timed out"

        // 5. Editor rejects commitVoiceText -> "Could not insert transcribed text" & transcript NEVER logged
        editor.allowCommit = false
        controller.toggleDictation(isPasswordField = false, isIncognitoMode = false)
        testScheduler.runCurrent()
        audio.emitChunk(ShortArray(1024) { 4000 })
        asr.listener!!.onUtteranceResult("SecretTranscriptText", startSample = 0L, sampleCount = 1024L)
        controller.stopDictation()
        testScheduler.runCurrent()
        asr.listener!!.onSessionFinished()
        controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Error>().message shouldBe
            "Could not insert transcribed text"
        diag.records.none { it.third.contains("SecretTranscriptText") }.shouldBeTrue()
    }

    @Test
    fun `propagates backend lastError on model load failure and suppresses diagnostics in incognito`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val asr = FakeAsrBackend().apply {
            loadGate = CompletableDeferred<Boolean>().apply { complete(false) }
            lastError = "Invalid ASR bundle: Missing tokens.txt"
        }
        val audio = FakeAudioSource()
        val diag = RecordingDiagnosticSink()
        val controller = MyboardVoiceController(
            asrBackend = asr,
            audioSource = audio,
            residencyCoordinator = MyboardMlResidencyCoordinator(
                FakeLlm(),
                asr,
                12L * 1024 * 1024 * 1024,
                { MlResidencyPolicy.AUTO },
            ),
            configProvider = {
                MyboardVoiceRuntimeConfig(enabled = true, activeBundle = testBundle, autoStopSilenceSeconds = 0)
            },
            hasMicPermission = { true },
            requestMicPermission = {},
            openVoiceSettings = {},
            diagnosticSink = diag,
            dispatcher = dispatcher,
        )

        // Incognito session writes zero diagnostic records even on error, and error stays visible for 6s.
        controller.toggleDictation(isPasswordField = false, isIncognitoMode = true)
        testScheduler.runCurrent()
        controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Error>().message shouldBe
            "Invalid ASR bundle: Missing tokens.txt"
        diag.records shouldHaveSize 0

        // Still visible at 4s, auto-dismissed after 6s.
        testScheduler.advanceTimeBy(4_000L)
        testScheduler.runCurrent()
        controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Error>()

        testScheduler.advanceTimeBy(2_500L)
        testScheduler.runCurrent()
        controller.uiState.value shouldBe VoiceUiState.Idle
    }

    @Test
    fun `drives visualizer feed from RMS and VAD without emitting extra uiState updates during speech`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val asr = FakeAsrBackend()
        val audio = FakeAudioSource()
        var nowMs = 1_000L
        val controller = MyboardVoiceController(
            asrBackend = asr,
            audioSource = audio,
            residencyCoordinator = MyboardMlResidencyCoordinator(
                FakeLlm(),
                asr,
                12L * 1024 * 1024 * 1024,
                { MlResidencyPolicy.AUTO },
            ),
            configProvider = {
                MyboardVoiceRuntimeConfig(enabled = true, activeBundle = testBundle, autoStopSilenceSeconds = 0)
            },
            hasMicPermission = { true },
            requestMicPermission = {},
            openVoiceSettings = {},
            clockMs = { nowMs },
            dispatcher = dispatcher,
        )
        controller.attachEditorBridge(FakeEditor())

        controller.visualizerFeed.currentState shouldBe
            de.teamknowledge.myboard.voice.visualizer.DotMatrixVisualizerState.INACTIVE

        controller.toggleDictation(isPasswordField = false, isIncognitoMode = false)
        advanceUntilIdle()
        controller.visualizerFeed.currentState shouldBe
            de.teamknowledge.myboard.voice.visualizer.DotMatrixVisualizerState.LISTENING_SILENCE

        val uiStateSnapshot = controller.uiState.value
        // Emit several loud speech chunks: visualizer transitions to LISTENING_ACTIVE while uiState stays identical.
        repeat(6) {
            nowMs += 64L
            audio.emitChunk(ShortArray(1024) { 6000 })
        }
        controller.visualizerFeed.currentState shouldBe
            de.teamknowledge.myboard.voice.visualizer.DotMatrixVisualizerState.LISTENING_ACTIVE
        controller.uiState.value shouldBe uiStateSnapshot

        // Stop dictation -> visualizer enters static PROCESSING state (runCurrent without tripping 20s drain timeout).
        controller.stopDictation()
        testScheduler.runCurrent()
        controller.visualizerFeed.currentState shouldBe
            de.teamknowledge.myboard.voice.visualizer.DotMatrixVisualizerState.PROCESSING

        // Finish -> visualizer returns to INACTIVE.
        asr.listener!!.onSessionFinished()
        controller.visualizerFeed.currentState shouldBe
            de.teamknowledge.myboard.voice.visualizer.DotMatrixVisualizerState.INACTIVE
    }

    @Test
    fun `supports multi-step undo back to session start and refreshes auto-stop silence timer`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val asr = FakeAsrBackend()
        val audio = FakeAudioSource()
        val editor = FakeEditor("Start:")
        var nowMs = 1_000L
        val controller = MyboardVoiceController(
            asrBackend = asr,
            audioSource = audio,
            residencyCoordinator = MyboardMlResidencyCoordinator(
                FakeLlm(),
                asr,
                12L * 1024 * 1024 * 1024,
                { MlResidencyPolicy.AUTO },
            ),
            configProvider = {
                MyboardVoiceRuntimeConfig(
                    enabled = true,
                    activeBundle = testBundle,
                    autoStopSilenceSeconds = 4,
                )
            },
            hasMicPermission = { true },
            requestMicPermission = {},
            openVoiceSettings = {},
            clockMs = { nowMs },
            dispatcher = dispatcher,
        )
        controller.attachEditorBridge(editor)

        // Default VAD pause is shortened to 350 ms.
        MyboardVoiceRuntimeConfig().vadMinSilenceMs shouldBe 350

        controller.toggleDictation(isPasswordField = false, isIncognitoMode = false)
        testScheduler.runCurrent()

        // Commit 3 sequential utterances during the same voice session.
        asr.listener!!.onUtteranceResult("One.", startSample = 0L, sampleCount = 1600L)
        asr.listener!!.onUtteranceResult("Two.", startSample = 1600L, sampleCount = 1600L)
        asr.listener!!.onUtteranceResult("Three.", startSample = 3200L, sampleCount = 1600L)
        editor.text.toString() shouldBe "Start: One. Two. Three."
        controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Active>().canUndo.shouldBeTrue()

        // Wait 3 seconds (close to 4 s auto-stop), then tap Undo -> reverts "Three." AND refreshes timer!
        nowMs += 3_000L
        testScheduler.advanceTimeBy(3_000L)
        testScheduler.runCurrent()
        controller.isSessionActive.shouldBeTrue()

        controller.undoLastUtterance().shouldBeTrue()
        editor.text.toString() shouldBe "Start: One. Two."
        controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Active>().canUndo.shouldBeTrue()

        // Wait another 3 seconds (6 s total since last speech, but only 3 s since Undo) -> still active!
        nowMs += 3_000L
        testScheduler.advanceTimeBy(3_000L)
        testScheduler.runCurrent()
        controller.isSessionActive.shouldBeTrue()

        // Dictate a replacement utterance, then undo all the way back to "Start:".
        asr.listener!!.onUtteranceResult("Replacement.", startSample = 4800L, sampleCount = 1600L)
        editor.text.toString() shouldBe "Start: One. Two. Replacement."

        controller.undoLastUtterance().shouldBeTrue()
        editor.text.toString() shouldBe "Start: One. Two."
        controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Active>().canUndo.shouldBeTrue()

        controller.undoLastUtterance().shouldBeTrue()
        editor.text.toString() shouldBe "Start: One."
        controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Active>().canUndo.shouldBeTrue()

        controller.undoLastUtterance().shouldBeTrue()
        editor.text.toString() shouldBe "Start:"
        controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Active>().canUndo.shouldBeFalse()
        controller.undoLastUtterance().shouldBeFalse()

        // Now stop interacting for > 4 s -> auto-stop triggers cleanly.
        nowMs += 4_500L
        testScheduler.advanceTimeBy(4_500L)
        testScheduler.runCurrent()
        controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Active>().isTranscribing.shouldBeTrue()

        controller.cancelDictation()
    }

    @Test
    fun `stale async stop from previous session never stops microphone of newly started session`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val asr = FakeAsrBackend()
        val audio = FakeAudioSource()
        val editor = FakeEditor()
        val controller = MyboardVoiceController(
            asrBackend = asr,
            audioSource = audio,
            residencyCoordinator = MyboardMlResidencyCoordinator(
                FakeLlm(),
                asr,
                12L * 1024 * 1024 * 1024,
                { MlResidencyPolicy.AUTO },
            ),
            configProvider = {
                MyboardVoiceRuntimeConfig(enabled = true, activeBundle = testBundle, autoStopSilenceSeconds = 0)
            },
            hasMicPermission = { true },
            requestMicPermission = {},
            openVoiceSettings = {},
            dispatcher = dispatcher,
        )
        controller.attachEditorBridge(editor)

        // Session 1 starts and requests Stop, queueing async stopAudioJob on dispatcher (not run yet!).
        controller.toggleDictation(isPasswordField = false, isIncognitoMode = false)
        testScheduler.runCurrent()
        audio.emitChunk(ShortArray(512) { 2000 })
        controller.stopDictation()

        // Suppose :ml notifies session 1 finished before session 1's async stop coroutine runs,
        // and user immediately taps Mic for Session 2!
        asr.listener!!.onSessionFinished()
        controller.toggleDictation(isPasswordField = false, isIncognitoMode = false)
        testScheduler.runCurrent()

        // Session 2's microphone MUST remain recording and deliver audio to :ml!
        audio.isRecording.shouldBeTrue()
        val receivedBefore = asr.receivedChunks.size
        audio.emitChunk(ShortArray(512) { 1500 })
        asr.receivedChunks.size shouldBe receivedBefore + 1

        controller.cancelDictation()
    }

    @Test
    fun `quiet low-gain microphone speech is not misclassified as No speech detected`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val asr = FakeAsrBackend()
        val audio = FakeAudioSource()
        val controller = MyboardVoiceController(
            asrBackend = asr,
            audioSource = audio,
            residencyCoordinator = MyboardMlResidencyCoordinator(
                FakeLlm(),
                asr,
                12L * 1024 * 1024 * 1024,
                { MlResidencyPolicy.AUTO },
            ),
            configProvider = {
                MyboardVoiceRuntimeConfig(enabled = true, activeBundle = testBundle, autoStopSilenceSeconds = 0)
            },
            hasMicPermission = { true },
            requestMicPermission = {},
            openVoiceSettings = {},
            dispatcher = dispatcher,
        )
        controller.attachEditorBridge(FakeEditor())

        // Quiet speech (~0.006 RMS = amplitude ~200 on 16-bit PCM) with 0 utterances emitted
        // should report "Could not transcribe speech" (not "No speech detected").
        controller.toggleDictation(isPasswordField = false, isIncognitoMode = false)
        testScheduler.runCurrent()
        audio.emitChunk(ShortArray(512) { 200 })
        controller.stopDictation()
        testScheduler.runCurrent()
        asr.listener!!.onSessionFinished()
        controller.uiState.value.shouldBeInstanceOf<VoiceUiState.Error>().message shouldBe
            "Could not transcribe speech"
    }
}
