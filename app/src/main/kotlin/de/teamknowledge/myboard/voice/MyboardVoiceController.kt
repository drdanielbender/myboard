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
import de.teamknowledge.myboard.asr.MyboardAsrBackend
import de.teamknowledge.myboard.asr.MyboardAsrEngine
import de.teamknowledge.myboard.asr.MyboardAsrEventListener
import de.teamknowledge.myboard.diagnostics.DiagnosticLevel
import de.teamknowledge.myboard.diagnostics.MyboardDiagnosticSink
import de.teamknowledge.myboard.ml.MyboardMlResidencyCoordinator
import de.teamknowledge.myboard.voice.visualizer.VoiceVisualizerFeed
import de.teamknowledge.myboard.voice.visualizer.VoiceVisualizerMode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Runtime snapshot of Myboard Voice preferences (decoupled from JetPref for JVM unit tests).
 */
data class MyboardVoiceRuntimeConfig(
    val enabled: Boolean = true,
    val activeBundle: AsrBundleSpec? = null,
    val numThreads: Int = MyboardAsrEngine.DEFAULT_THREADS,
    val idleUnloadSeconds: Int = 30,
    val autoStopSilenceSeconds: Int = 8,
    val vadMinSilenceMs: Int = 350,
    val languageHint: String = "auto",
)

/**
 * Feature 3 handoff contract: emitted for each finalized ASR utterance so an opt-in fine-tuning
 * recorder can pair audio + raw transcript + subsequent user edits without altering Feature 2.
 *
 * When [isPrivateSession] is `true` or no listener is attached, [pcm16k] is always empty and
 * transient audio buffers are zeroed immediately.
 */
data class AsrUtteranceEvent(
    val utteranceId: String,
    val pcm16k: ShortArray,
    val rawTranscript: String,
    val committedStartOffset: Int,
    val committedEndOffset: Int,
    val modelId: String,
    val isPrivateSession: Boolean,
    val timestampMs: Long,
)

fun interface MyboardAsrUtteranceListener {
    fun onUtteranceCommitted(event: AsrUtteranceEvent)
}

/**
 * Editor bridge implemented by `ImeController` to read surrounding text and commit/undo voice text.
 */
interface MyboardVoiceEditorBridge {
    fun getTextBeforeCursor(): CharSequence
    fun getCursorOffset(): Int
    fun commitVoiceText(text: String): Boolean
    fun undoVoiceText(charsToDelete: Int): Boolean
}

/**
 * Compact E Ink-safe Smartbar dictation UI state.
 */
sealed interface VoiceUiState {
    data object Idle : VoiceUiState
    data object NoModel : VoiceUiState
    data object PermissionRequired : VoiceUiState
    data class Blocked(val reason: String) : VoiceUiState
    data class Error(val message: String) : VoiceUiState
    data class Active(
        val isLoadingModel: Boolean,
        val isTranscribing: Boolean,
        val canUndo: Boolean,
    ) : VoiceUiState
}

enum class VoiceToggleResult {
    HANDLED,
    FALLBACK_TO_EXTERNAL_VOICE,
}

/**
 * Coordinates zero-wait voice dictation:
 * - Starts `AudioRecord` immediately on mic tap while concurrently coordinating `:ml` residency
 *   and loading `sherpa-onnx` (`parakeet-ultra-int4` or any imported bundle).
 * - Buffers incoming 16 kHz PCM frames in memory while `:ml` loads, then drains them in exact
 *   chronological order into Silero VAD + ASR so zero leading syllables are clipped.
 * - Handles silence auto-stop, 1-tap Undo of the last committed utterance, password hard-block,
 *   incognito zero-retention, and `handleFinishInputView()` teardown.
 */
class MyboardVoiceController(
    private val asrBackend: MyboardAsrBackend,
    private val audioSource: MyboardAudioSource,
    private val residencyCoordinator: MyboardMlResidencyCoordinator,
    private val configProvider: () -> MyboardVoiceRuntimeConfig,
    private val hasMicPermission: () -> Boolean,
    private val requestMicPermission: () -> Unit,
    private val openVoiceSettings: () -> Unit,
    private val diagnosticSink: MyboardDiagnosticSink = MyboardDiagnosticSink.NoOp,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private data class UndoRecord(
        val insertedLength: Int,
        val expectedEndOffset: Int,
    )

    private val scope = CoroutineScope(dispatcher + SupervisorJob())
    private val audioLock = Any()
    private val recorderLock = Any()
    private val sessionGen = AtomicLong(0L)
    private var recorderOwnerSessionId: Long = 0L

    private val preLoadQueue = ArrayDeque<ShortArray>()
    private var preLoadQueuedSamples = 0

    // Optional session audio ring retained ONLY when a Feature 3 listener is attached & non-private.
    private val feature3AudioChunks = ArrayDeque<ShortArray>()
    private var feature3BaseSample: Long = 0L
    private var feature3TotalSamples: Long = 0L

    @Volatile
    private var editorBridge: MyboardVoiceEditorBridge? = null

    @Volatile
    private var utteranceListener: MyboardAsrUtteranceListener? = null

    @Volatile
    private var activeSessionId: Long = 0L

    @Volatile
    private var sessionReadyInMl: Boolean = false

    @Volatile
    private var stopRequested: Boolean = false

    @Volatile
    private var isPrivateSession: Boolean = false

    @Volatile
    private var activeModelId: String = ""

    private val undoLock = Any()
    private val undoStack = ArrayDeque<UndoRecord>()

    @Volatile
    private var lastSpeechActivityMs: Long = 0L

    @Volatile
    private var vadSpeechDetected: Boolean = false

    @Volatile
    private var sessionStartedAtMs: Long = 0L

    @Volatile
    private var sessionAudioChunks: Int = 0

    @Volatile
    private var sessionAudioSamples: Long = 0L

    @Volatile
    private var sessionNonZeroSamples: Long = 0L

    @Volatile
    private var sessionMaxRms: Float = 0f

    @Volatile
    private var sessionPreLoadDroppedSamples: Long = 0L

    @Volatile
    private var sessionUtterancesReceived: Int = 0

    @Volatile
    private var sessionUtterancesCommitted: Int = 0

    @Volatile
    private var sessionCommitFailed: Boolean = false

    @Volatile
    private var sessionStopReason: String = ""

    @Volatile
    private var loggedIpcSendFailure: Boolean = false

    /**
     * Event-driven, allocation-free audio-level and VAD signal feed consumed directly by the
     * E-Ink dot-matrix visualizer without triggering Smartbar recompositions.
     */
    val visualizerFeed: VoiceVisualizerFeed = VoiceVisualizerFeed()

    @Volatile
    private var pendingStartAfterPermission: Boolean = false

    private var loadAndStartJob: Job? = null
    private var stopAudioJob: Job? = null
    private var autoStopJob: Job? = null
    private var finishTimeoutJob: Job? = null
    private var transientNoticeJob: Job? = null

    private val _uiState = MutableStateFlow<VoiceUiState>(VoiceUiState.Idle)
    val uiState: StateFlow<VoiceUiState> = _uiState.asStateFlow()

    val isSessionActive: Boolean
        get() = activeSessionId != 0L

    val isPrivateSessionActive: Boolean
        get() = isSessionActive && isPrivateSession

    private fun diag(level: DiagnosticLevel, message: String) {
        if (!isPrivateSession) {
            diagnosticSink.record(level, "VOICE", message)
        }
    }

    private val backendListener = object : MyboardAsrEventListener {
        override fun onPartialResult(text: String) {
            // Intentionally not displayed in the Smartbar (spectrum-only minimalist UI).
        }

        override fun onUtteranceResult(text: String, startSample: Long, sampleCount: Long) {
            val sid = activeSessionId
            if (sid == 0L) return
            handleUtteranceCommitted(sid, text, startSample, sampleCount)
        }

        override fun onSessionFinished() {
            val sid = activeSessionId
            if (sid == 0L) return
            if (stopRequested) {
                completeFinishedSession(sid)
            }
        }

        override fun onSpeechStateChanged(speechDetected: Boolean) {
            if (activeSessionId == 0L) return
            vadSpeechDetected = speechDetected
            if (speechDetected) {
                lastSpeechActivityMs = clockMs()
            }
        }

        override fun onError(message: String) {
            val sid = activeSessionId
            if (sid == 0L) return
            diag(DiagnosticLevel.ERROR, "session=$sid backend onError: $message")
            abortSessionWithError(message)
        }

        override fun onServiceDisconnected() {
            val sid = activeSessionId
            vadSpeechDetected = false
        synchronized(undoLock) {
            undoStack.clear()
        }
        visualizerFeed.setMode(VoiceVisualizerMode.INACTIVE)
        if (sid != 0L) {
                diag(DiagnosticLevel.ERROR, "session=$sid :ml service disconnected during active session")
                abortSessionWithError("ML voice service restarted; tap mic to resume.")
            }
        }
    }

    init {
        asrBackend.setEventListener(backendListener)
    }

    fun attachEditorBridge(bridge: MyboardVoiceEditorBridge?) {
        editorBridge = bridge
    }

    fun setUtteranceListener(listener: MyboardAsrUtteranceListener?) {
        utteranceListener = listener
    }

    fun onMicPermissionResult(granted: Boolean, isPasswordField: Boolean, isIncognitoMode: Boolean) {
        val shouldStart = pendingStartAfterPermission
        pendingStartAfterPermission = false
        if (!granted) {
            if (!isIncognitoMode) {
                diagnosticSink.warn("VOICE", "mic permission denied")
            }
            showTransientState(VoiceUiState.Error("Microphone permission denied."), ERROR_NOTICE_MS)
            return
        }
        if (shouldStart) {
            toggleDictation(isPasswordField = isPasswordField, isIncognitoMode = isIncognitoMode)
        } else if (_uiState.value is VoiceUiState.PermissionRequired) {
            _uiState.value = VoiceUiState.Idle
        }
    }

    fun openSettingsFromSmartbar() {
        dismissNotice()
        openVoiceSettings()
    }

    fun dismissNotice() {
        transientNoticeJob?.cancel()
        if (!isSessionActive) {
            _uiState.value = VoiceUiState.Idle
        }
    }

    /**
     * Called when the user taps the Smartbar mic button (`ImeActions.ExternalVoiceInput`).
     */
    fun toggleDictation(
        isPasswordField: Boolean,
        isIncognitoMode: Boolean,
    ): VoiceToggleResult {
        val config = configProvider()
        if (!config.enabled) {
            return VoiceToggleResult.FALLBACK_TO_EXTERNAL_VOICE
        }

        if (isSessionActive) {
            stopDictation()
            return VoiceToggleResult.HANDLED
        }

        startDictation(config, isPasswordField, isIncognitoMode)
        return VoiceToggleResult.HANDLED
    }

    private fun startDictation(
        config: MyboardVoiceRuntimeConfig,
        isPasswordField: Boolean,
        isIncognitoMode: Boolean,
    ) {
        transientNoticeJob?.cancel()

        if (isPasswordField) {
            showTransientState(
                VoiceUiState.Blocked("Voice disabled in password field"),
                TRANSIENT_NOTICE_MS,
            )
            return
        }

        if (!hasMicPermission()) {
            if (!isIncognitoMode) {
                diagnosticSink.warn("VOICE", "start blocked: missing RECORD_AUDIO permission")
            }
            pendingStartAfterPermission = true
            _uiState.value = VoiceUiState.PermissionRequired
            requestMicPermission()
            return
        }

        val bundle = config.activeBundle
        if (bundle == null) {
            if (!isIncognitoMode) {
                diagnosticSink.warn("VOICE", "start blocked: no active ASR model")
            }
            _uiState.value = VoiceUiState.NoModel
            return
        }

        val sid = sessionGen.incrementAndGet()
        synchronized(audioLock) {
            clearPreLoadQueueLocked()
            clearFeature3AudioLocked()
            sessionReadyInMl = false
            stopRequested = false
            activeSessionId = sid
        }
        isPrivateSession = isIncognitoMode
        activeModelId = bundle.bundleName
        synchronized(undoLock) {
            undoStack.clear()
        }
        val startMs = clockMs()
        sessionStartedAtMs = startMs
        lastSpeechActivityMs = startMs
        vadSpeechDetected = false
        sessionAudioChunks = 0
        sessionAudioSamples = 0L
        sessionNonZeroSamples = 0L
        sessionMaxRms = 0f
        sessionPreLoadDroppedSamples = 0L
        sessionUtterancesReceived = 0
        sessionUtterancesCommitted = 0
        sessionCommitFailed = false
        sessionStopReason = ""
        loggedIpcSendFailure = false

        diag(
            DiagnosticLevel.INFO,
            "session=$sid start model=${bundle.bundleName} threads=${config.numThreads} " +
                "vadMinSilMs=${config.vadMinSilenceMs} autoStopSec=${config.autoStopSilenceSeconds} " +
                "alreadyLoaded=${asrBackend.isReady()}",
        )

        asrBackend.cancelIdleUnload()
        stopAudioJob?.cancel()

        // 1. Start microphone capture IMMEDIATELY (zero wait while sherpa-onnx loads in parallel).
        //    Serialized via recorderLock so a prior session's async stop can never collide with or
        //    kill this newly started capture.
        val micStarted = synchronized(recorderLock) {
            recorderOwnerSessionId = sid
            audioSource.start(
                onChunk = { chunk -> onAudioChunkCaptured(sid, chunk) },
                onError = { err ->
                    if (activeSessionId == sid) {
                        diag(DiagnosticLevel.ERROR, "session=$sid mic error: $err")
                        abortSessionWithError(err)
                    }
                },
            ).also { started ->
                if (!started) {
                    recorderOwnerSessionId = 0L
                }
            }
        }
        if (!micStarted) {
            synchronized(audioLock) {
                activeSessionId = 0L
                clearPreLoadQueueLocked()
            }
            if (_uiState.value !is VoiceUiState.Error) {
                diag(DiagnosticLevel.ERROR, "session=$sid audioSource.start returned false")
                showTransientState(VoiceUiState.Error("Could not start microphone."), ERROR_NOTICE_MS)
            }
            return
        }

        val alreadyLoaded = asrBackend.isReady()
        visualizerFeed.setMode(VoiceVisualizerMode.LISTENING)
        _uiState.value = VoiceUiState.Active(
            isLoadingModel = !alreadyLoaded,
            isTranscribing = false,
            canUndo = false,
        )

        // 2. Concurrently coordinate :ml residency and load sherpa-onnx + parakeet-ultra-int4.
        loadAndStartJob?.cancel()
        loadAndStartJob = scope.launch {
            residencyCoordinator.prepareForAsrLoad()
            val loaded = asrBackend.ensureModelLoaded(
                bundleDir = bundle.bundleDir,
                numThreads = config.numThreads,
                vadThreshold = MyboardAsrEngine.DEFAULT_VAD_THRESHOLD,
                vadMinSilenceSec = (config.vadMinSilenceMs / 1000.0f).coerceIn(0.2f, 2.5f),
                vadMaxSpeechSec = MyboardAsrEngine.DEFAULT_VAD_MAX_SPEECH_SEC,
                languageHint = config.languageHint,
            )
            if (activeSessionId != sid) return@launch
            if (!loaded) {
                val detail = asrBackend.lastError?.takeIf { it.isNotBlank() }
                    ?: "Failed to load ASR model '${bundle.bundleName}'."
                diag(DiagnosticLevel.ERROR, "session=$sid load failed: $detail")
                abortSessionWithError(detail)
                return@launch
            }

            val sessionStarted = asrBackend.startSession(clearPrevious = true)
            if (activeSessionId != sid) return@launch
            if (!sessionStarted) {
                val detail = asrBackend.lastError?.takeIf { it.isNotBlank() }
                    ?: "Could not start ASR session."
                diag(DiagnosticLevel.ERROR, "session=$sid startSession failed: $detail")
                abortSessionWithError(detail)
                return@launch
            }

            // Drain any PCM captured while sherpa-onnx was loading in exact chronological order.
            val shouldFinishImmediately: Boolean
            var drainedChunks = 0
            var drainedSamples = 0L
            synchronized(audioLock) {
                if (activeSessionId != sid) {
                    clearPreLoadQueueLocked()
                    return@launch
                }
                while (preLoadQueue.isNotEmpty()) {
                    val queued = preLoadQueue.removeFirst()
                    preLoadQueuedSamples = (preLoadQueuedSamples - queued.size).coerceAtLeast(0)
                    drainedChunks++
                    drainedSamples += queued.size
                    val sent = asrBackend.acceptAudioPcm16(queued)
                    if (!sent && !loggedIpcSendFailure) {
                        loggedIpcSendFailure = true
                        diag(DiagnosticLevel.ERROR, "session=$sid acceptAudioPcm16 failed during preload drain")
                    }
                    queued.fill(0)
                }
                sessionReadyInMl = true
                shouldFinishImmediately = stopRequested
            }
            if (drainedChunks > 0 || sessionPreLoadDroppedSamples > 0L) {
                diag(
                    DiagnosticLevel.INFO,
                    "session=$sid drained preload chunks=$drainedChunks samples=$drainedSamples dropped=$sessionPreLoadDroppedSamples",
                )
            }

            // Reset silence watchdog from when model became ready so cold load doesn't eat silence timeout.
            lastSpeechActivityMs = clockMs()

            val current = _uiState.value as? VoiceUiState.Active
            if (current != null && activeSessionId == sid) {
                _uiState.value = current.copy(
                    isLoadingModel = false,
                    isTranscribing = shouldFinishImmediately,
                )
            }

            if (shouldFinishImmediately) {
                stopRecorderForSession(sid)
                if (activeSessionId == sid) {
                    triggerBackendFinish(sid)
                }
            } else {
                startSilenceAutoStopWatchdog(sid, config.autoStopSilenceSeconds)
            }
        }
    }

    /**
     * Stops capturing new microphone audio and flushes any remaining spoken words through ASR.
     */
    fun stopDictation(reason: String = "user_stop") {
        val sid = activeSessionId
        if (sid == 0L) return

        autoStopJob?.cancel()

        val readyNow: Boolean
        synchronized(audioLock) {
            if (activeSessionId != sid || stopRequested) return
            stopRequested = true
            sessionStopReason = reason
            readyNow = sessionReadyInMl
        }
        diag(DiagnosticLevel.INFO, "session=$sid stop reason=$reason readyInMl=$readyNow chunks=$sessionAudioChunks")

        vadSpeechDetected = false
        visualizerFeed.setMode(VoiceVisualizerMode.PROCESSING)
        val current = _uiState.value as? VoiceUiState.Active
        if (current != null) {
            _uiState.value = current.copy(
                isTranscribing = true,
            )
        }

        // Stop AudioRecord off the main UI thread so tapping Stop reacts instantaneously.
        // Guarded by recorderOwnerSessionId so a delayed stop from an earlier session can never
        // stop a newer session's microphone.
        stopAudioJob = scope.launch {
            stopRecorderForSession(sid)
            if (readyNow && activeSessionId == sid) {
                triggerBackendFinish(sid)
            }
        }
    }

    /**
     * Immediately aborts recording/transcription without committing pending audio.
     */
    fun cancelDictation() {
        val sid = activeSessionId
        pendingStartAfterPermission = false
        transientNoticeJob?.cancel()
        autoStopJob?.cancel()
        finishTimeoutJob?.cancel()
        loadAndStartJob?.cancel()
        stopAudioJob?.cancel()
        stopRecorderUnconditionally()

        synchronized(audioLock) {
            activeSessionId = 0L
            sessionReadyInMl = false
            stopRequested = false
            clearPreLoadQueueLocked()
            clearFeature3AudioLocked()
        }

        vadSpeechDetected = false
        synchronized(undoLock) {
            undoStack.clear()
        }
        visualizerFeed.setMode(VoiceVisualizerMode.INACTIVE)
        if (sid != 0L) {
            diag(
                DiagnosticLevel.INFO,
                "session=$sid cancel chunks=$sessionAudioChunks samples=$sessionAudioSamples committed=$sessionUtterancesCommitted",
            )
            asrBackend.cancelSession()
            armIdleUnload()
        }
        _uiState.value = VoiceUiState.Idle
    }

    /**
     * Called on `handleFinishInputView()` or when focus enters a password field.
     */
    fun onInputViewFinishedOrPasswordEntered(isPasswordField: Boolean = false) {
        if (isSessionActive) {
            cancelDictation()
            if (isPasswordField) {
                showTransientState(
                    VoiceUiState.Blocked("Voice disabled in password field"),
                    TRANSIENT_NOTICE_MS,
                )
            }
        } else if (_uiState.value !is VoiceUiState.Idle) {
            _uiState.value = VoiceUiState.Idle
        }
    }

    /**
     * Reverts the most recently committed voice utterance in the current session if the cursor is
     * still right after it. Can be invoked repeatedly to step back all the way to the start of the
     * voice transcription session. Pressing Undo also refreshes the silence auto-stop timer.
     */
    fun undoLastUtterance(): Boolean {
        if (isSessionActive) {
            lastSpeechActivityMs = clockMs()
        }
        val record = synchronized(undoLock) { undoStack.lastOrNull() } ?: return false
        val bridge = editorBridge ?: return false
        if (bridge.getCursorOffset() != record.expectedEndOffset) {
            synchronized(undoLock) {
                undoStack.clear()
            }
            updateCanUndo(false)
            return false
        }
        val undone = bridge.undoVoiceText(record.insertedLength)
        val hasMore = synchronized(undoLock) {
            if (undoStack.lastOrNull() == record) {
                undoStack.removeLast()
            }
            undoStack.isNotEmpty()
        }
        if (isSessionActive) {
            lastSpeechActivityMs = clockMs()
        }
        updateCanUndo(hasMore)
        return undone
    }

    private fun onAudioChunkCaptured(sid: Long, chunk: ShortArray) {
        val rms = MyboardAudioRecorder.computeRms(chunk)
        val now = clockMs()
        if (rms >= SPEECH_RMS_ACTIVITY_THRESHOLD) {
            lastSpeechActivityMs = now
        }
        var nonZeroInChunk = 0L
        for (s in chunk) {
            if (s.toInt() != 0) nonZeroInChunk++
        }

        if (!stopRequested && activeSessionId == sid) {
            visualizerFeed.onRmsSample(rms)
            if (visualizerFeed.currentState == de.teamknowledge.myboard.voice.visualizer.DotMatrixVisualizerState.LISTENING_ACTIVE) {
                lastSpeechActivityMs = now
            }
        }

        var sentToBackend = false
        synchronized(audioLock) {
            if (activeSessionId != sid || stopRequested) {
                chunk.fill(0)
                return
            }
            sessionAudioChunks++
            sessionAudioSamples += chunk.size
            sessionNonZeroSamples += nonZeroInChunk
            if (rms > sessionMaxRms) {
                sessionMaxRms = rms
            }
            if (!isPrivateSession && utteranceListener != null) {
                appendFeature3AudioLocked(chunk.copyOf())
            }
            if (sessionReadyInMl) {
                sentToBackend = true
            } else {
                // Bound pre-load queue to MAX_PRELOAD_SAMPLES (~30 s) so memory stays strictly bounded.
                while (preLoadQueuedSamples + chunk.size > MAX_PRELOAD_SAMPLES && preLoadQueue.isNotEmpty()) {
                    val dropped = preLoadQueue.removeFirst()
                    preLoadQueuedSamples -= dropped.size
                    sessionPreLoadDroppedSamples += dropped.size
                    dropped.fill(0)
                }
                preLoadQueue.addLast(chunk)
                preLoadQueuedSamples += chunk.size
            }
        }

        if (sentToBackend) {
            val sent = asrBackend.acceptAudioPcm16(chunk)
            if (!sent && !loggedIpcSendFailure) {
                loggedIpcSendFailure = true
                diag(DiagnosticLevel.ERROR, "session=$sid acceptAudioPcm16 returned false")
            }
            chunk.fill(0)
        }
    }

    private fun triggerBackendFinish(sid: Long) {
        asrBackend.finishSession()
        finishTimeoutJob?.cancel()
        finishTimeoutJob = scope.launch {
            delay(FINISH_DRAIN_TIMEOUT_MS)
            completeFinishedSession(sid, timedOut = true)
        }
    }

    private fun handleUtteranceCommitted(
        sid: Long,
        rawTranscript: String,
        startSample: Long,
        sampleCount: Long,
    ) {
        sessionUtterancesReceived++
        val bridge = editorBridge
        if (bridge == null) {
            sessionCommitFailed = true
            diag(DiagnosticLevel.ERROR, "session=$sid commit skipped: editorBridge=null rawChars=${rawTranscript.length}")
            return
        }
        val before = bridge.getTextBeforeCursor()
        val formatted = VoiceTextFormatter.formatForInsertion(before, rawTranscript)
        if (formatted.isEmpty()) {
            diag(DiagnosticLevel.WARN, "session=$sid commit skipped: formatted empty rawChars=${rawTranscript.length}")
            return
        }

        val startOffset = bridge.getCursorOffset()
        val committed = bridge.commitVoiceText(formatted)
        if (!committed) {
            sessionCommitFailed = true
            diag(DiagnosticLevel.ERROR, "session=$sid commitVoiceText returned false chars=${formatted.length}")
            return
        }
        sessionUtterancesCommitted++
        lastSpeechActivityMs = clockMs()
        diag(DiagnosticLevel.INFO, "session=$sid committed utterance #$sessionUtterancesCommitted chars=${formatted.length}")
        val endOffset = startOffset + formatted.length

        synchronized(undoLock) {
            // If user moved/edited the cursor manually between utterances, keep undo contiguous
            // from the new insertion point so earlier unrelated edits are never corrupted.
            if (undoStack.isNotEmpty() && undoStack.last().expectedEndOffset != startOffset) {
                undoStack.clear()
            }
            undoStack.addLast(
                UndoRecord(
                    insertedLength = formatted.length,
                    expectedEndOffset = endOffset,
                ),
            )
        }

        val listener = utteranceListener
        if (listener != null) {
            val pcm = if (!isPrivateSession) {
                extractFeature3Audio(startSample, sampleCount)
            } else {
                ShortArray(0)
            }
            listener.onUtteranceCommitted(
                AsrUtteranceEvent(
                    utteranceId = UUID.randomUUID().toString(),
                    pcm16k = pcm,
                    rawTranscript = rawTranscript,
                    committedStartOffset = startOffset,
                    committedEndOffset = endOffset,
                    modelId = activeModelId,
                    isPrivateSession = isPrivateSession,
                    timestampMs = clockMs(),
                ),
            )
        }

        val current = _uiState.value as? VoiceUiState.Active
        if (current != null && activeSessionId == sid && !current.canUndo) {
            _uiState.value = current.copy(canUndo = true)
        }
        // Session closure is driven cleanly by onSessionFinished() from :ml (with safety fallback).
    }

    private fun completeFinishedSession(sid: Long, timedOut: Boolean = false) {
        synchronized(audioLock) {
            if (activeSessionId != sid) return
            activeSessionId = 0L
            sessionReadyInMl = false
            stopRequested = false
            clearPreLoadQueueLocked()
            clearFeature3AudioLocked()
        }
        autoStopJob?.cancel()
        finishTimeoutJob?.cancel()
        stopRecorderForSession(sid)
        vadSpeechDetected = false
        synchronized(undoLock) {
            undoStack.clear()
        }
        visualizerFeed.setMode(VoiceVisualizerMode.INACTIVE)
        armIdleUnload()

        val durMs = (clockMs() - sessionStartedAtMs).coerceAtLeast(0L)
        val maxRmsStr = String.format(Locale.US, "%.4f", sessionMaxRms)
        val summary = "session=$sid finished reason=${sessionStopReason.ifEmpty { "unknown" }} " +
            "timedOut=$timedOut durMs=$durMs chunks=$sessionAudioChunks samples=$sessionAudioSamples " +
            "nonZero=$sessionNonZeroSamples maxRms=$maxRmsStr received=$sessionUtterancesReceived " +
            "committed=$sessionUtterancesCommitted commitFailed=$sessionCommitFailed"

        val noticeError: String? = when {
            timedOut && sessionUtterancesCommitted == 0 -> "Transcription timed out"
            sessionCommitFailed && sessionUtterancesCommitted == 0 -> "Could not insert transcribed text"
            sessionUtterancesCommitted == 0 && (sessionAudioChunks == 0 || sessionNonZeroSamples == 0L) ->
                "Mic input silent — no audio captured"
            sessionUtterancesCommitted == 0 && sessionMaxRms < SPEECH_RMS_ACTIVITY_THRESHOLD ->
                "No speech detected"
            sessionUtterancesCommitted == 0 ->
                "Could not transcribe speech"
            else -> null
        }

        if (noticeError != null) {
            val level = if (timedOut || sessionCommitFailed || sessionAudioChunks == 0 || sessionNonZeroSamples == 0L) {
                DiagnosticLevel.ERROR
            } else {
                DiagnosticLevel.WARN
            }
            diag(level, "$summary -> notice='$noticeError'")
            showTransientState(VoiceUiState.Error(noticeError), ERROR_NOTICE_MS)
        } else {
            diag(DiagnosticLevel.INFO, summary)
            _uiState.value = VoiceUiState.Idle
        }
    }

    private fun startSilenceAutoStopWatchdog(sid: Long, autoStopSeconds: Int) {
        autoStopJob?.cancel()
        if (autoStopSeconds <= 0) return
        val timeoutMs = autoStopSeconds * 1_000L
        autoStopJob = scope.launch {
            while (activeSessionId == sid && !stopRequested) {
                delay(500L)
                if (vadSpeechDetected) {
                    lastSpeechActivityMs = clockMs()
                    continue
                }
                if (clockMs() - lastSpeechActivityMs >= timeoutMs) {
                    stopDictation(reason = "silence_autostop")
                    break
                }
            }
        }
    }

    private fun abortSessionWithError(message: String) {
        autoStopJob?.cancel()
        finishTimeoutJob?.cancel()
        loadAndStartJob?.cancel()
        stopAudioJob?.cancel()
        stopRecorderUnconditionally()
        synchronized(audioLock) {
            activeSessionId = 0L
            sessionReadyInMl = false
            stopRequested = false
            clearPreLoadQueueLocked()
            clearFeature3AudioLocked()
        }
        asrBackend.cancelSession()
        vadSpeechDetected = false
        synchronized(undoLock) {
            undoStack.clear()
        }
        visualizerFeed.setMode(VoiceVisualizerMode.INACTIVE)
        armIdleUnload()
        showTransientState(VoiceUiState.Error(message), ERROR_NOTICE_MS)
    }

    private fun showTransientState(state: VoiceUiState, durationMs: Long) {
        _uiState.value = state
        transientNoticeJob?.cancel()
        transientNoticeJob = scope.launch {
            delay(durationMs)
            if (!isSessionActive && _uiState.value == state) {
                _uiState.value = VoiceUiState.Idle
            }
        }
    }

    private fun updateCanUndo(canUndo: Boolean) {
        val current = _uiState.value as? VoiceUiState.Active ?: return
        if (current.canUndo != canUndo) {
            _uiState.value = current.copy(canUndo = canUndo)
        }
    }

    private fun stopRecorderForSession(sid: Long) {
        synchronized(recorderLock) {
            if (recorderOwnerSessionId == sid) {
                recorderOwnerSessionId = 0L
                audioSource.stop()
            }
        }
    }

    private fun stopRecorderUnconditionally() {
        synchronized(recorderLock) {
            recorderOwnerSessionId = 0L
            audioSource.stop()
        }
    }

    private fun armIdleUnload() {
        val delayMs = configProvider().idleUnloadSeconds.coerceAtLeast(5) * 1_000L
        asrBackend.notifyIdle(delayMs)
    }

    private fun clearPreLoadQueueLocked() {
        while (preLoadQueue.isNotEmpty()) {
            preLoadQueue.removeFirst().fill(0)
        }
        preLoadQueuedSamples = 0
    }

    private fun appendFeature3AudioLocked(chunk: ShortArray) {
        feature3AudioChunks.addLast(chunk)
        feature3TotalSamples += chunk.size
        while (feature3TotalSamples - feature3BaseSample > MAX_FEATURE3_RING_SAMPLES && feature3AudioChunks.isNotEmpty()) {
            val dropped = feature3AudioChunks.removeFirst()
            feature3BaseSample += dropped.size
            dropped.fill(0)
        }
    }

    private fun extractFeature3Audio(startSample: Long, sampleCount: Long): ShortArray {
        if (sampleCount <= 0L) return ShortArray(0)
        synchronized(audioLock) {
            val requestedEnd = startSample + sampleCount
            val availableStart = maxOf(startSample, feature3BaseSample)
            val availableEnd = minOf(requestedEnd, feature3TotalSamples)
            val outLen = (availableEnd - availableStart).toInt()
            if (outLen <= 0) return ShortArray(0)

            val out = ShortArray(outLen)
            var outPos = 0
            var cursor = feature3BaseSample
            for (chunk in feature3AudioChunks) {
                val chunkEnd = cursor + chunk.size
                if (chunkEnd > availableStart && cursor < availableEnd) {
                    val copyStart = (availableStart - cursor).coerceAtLeast(0L).toInt()
                    val copyEnd = (availableEnd - cursor).coerceAtMost(chunk.size.toLong()).toInt()
                    val len = copyEnd - copyStart
                    if (len > 0) {
                        chunk.copyInto(out, destinationOffset = outPos, startIndex = copyStart, endIndex = copyEnd)
                        outPos += len
                    }
                }
                cursor = chunkEnd
                if (cursor >= availableEnd) break
            }
            return out
        }
    }

    private fun clearFeature3AudioLocked() {
        while (feature3AudioChunks.isNotEmpty()) {
            feature3AudioChunks.removeFirst().fill(0)
        }
        feature3BaseSample = 0L
        feature3TotalSamples = 0L
    }

    companion object {
        /** Max 30 s buffered in memory while model cold-loads (~960 KB). */
        private const val MAX_PRELOAD_SAMPLES = MyboardAsrEngine.SAMPLE_RATE * 30
        /** Max 30 s retained in-memory ring when a Feature 3 listener is attached. */
        private const val MAX_FEATURE3_RING_SAMPLES = MyboardAsrEngine.SAMPLE_RATE * 30
        /** Quiet-mic-safe RMS threshold (4x above ~0.0003 room noise; covers ~0.002+ ultra-quiet mics). */
        private const val SPEECH_RMS_ACTIVITY_THRESHOLD = 0.0012f
        private const val TRANSIENT_NOTICE_MS = 3_000L
        private const val ERROR_NOTICE_MS = 6_000L
        /** Safety failsafe only; normal finish closes immediately via onSessionFinished(). */
        private const val FINISH_DRAIN_TIMEOUT_MS = 20_000L
    }
}
