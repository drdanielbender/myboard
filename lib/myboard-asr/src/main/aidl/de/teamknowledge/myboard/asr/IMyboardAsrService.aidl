package de.teamknowledge.myboard.asr;

import de.teamknowledge.myboard.asr.IMyboardAsrCallback;

/**
 * Binder IPC interface to the isolated `:ml` ASR service (`MyboardAsrService`).
 */
interface IMyboardAsrService {
    boolean loadModel(
        String bundleDir,
        int numThreads,
        float vadThreshold,
        float vadMinSilenceSec,
        float vadMaxSpeechSec,
        String languageHint
    );

    void unloadModel();

    boolean isModelLoaded();

    String getModelInfo();

    /** Returns the most recent concise load/session failure reason, or empty string if none. */
    String getLastError();

    boolean startSession(boolean clearPrevious);

    /** Accepts 16 kHz mono signed 16-bit little-endian PCM audio bytes. */
    void acceptAudioPcm16Le(in byte[] pcm16Le);

    /** Flushes remaining buffered audio, decodes final segment(s), and closes the session. */
    void finishSession();

    /** Immediately aborts the active session and clears buffers without emitting text. */
    void cancelSession();

    /** Arms idle unload timer after dictation ends. */
    void notifyIdle(long unloadDelayMs);

    void cancelIdleUnload();

    void registerCallback(IMyboardAsrCallback cb);
}
