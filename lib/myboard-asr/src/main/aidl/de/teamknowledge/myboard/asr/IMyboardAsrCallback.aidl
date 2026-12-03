package de.teamknowledge.myboard.asr;

/**
 * Asynchronous callback from [MyboardAsrService] (`:ml`) back to the IME client process.
 */
oneway interface IMyboardAsrCallback {
    /** Emits intermediate text for streaming recognizers (or VAD status updates). */
    void onPartialResult(String text);

    /** Emits a finalized utterance transcript with sample range relative to session start. */
    void onUtteranceResult(String text, long startSample, long sampleCount);

    /** Emitted strictly after finishSession() completes all pending decodes and flushes. */
    void onSessionFinished();

    /** Emits speech/silence transitions from Silero VAD. */
    void onSpeechStateChanged(boolean speechDetected);

    /** Emits a non-fatal or fatal ASR error message for the active session. */
    void onError(String message);

    /** Notifies the client when `:ml` unloads the ASR model due to idle timeout or memory trim. */
    void onModelUnloaded();

    /** Emits strictly metadata-only diagnostic events (never transcripts or audio). */
    void onDiagnosticEvent(String level, String tag, String message);
}
