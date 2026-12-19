---
title: Voice ASR & VAD Internals
description: Technical reference for :lib:myboard-asr, sherpa-onnx v2.0.3, Silero VAD, cold-start PCM buffering, and the dot-matrix visualizer.
---

Myboard's on-device voice transcription subsystem spans `:lib:myboard-asr` (native runtime and isolated `:ml` AIDL service) and `app/src/main/kotlin/de/teamknowledge/myboard/voice/` (foreground audio capture, Smartbar dictation UI, formatting, undo, and model management).

## 1. Vendored `sherpa-onnx` Runtime (`:lib:myboard-asr`)

- **Upstream**: [`k2-fsa/sherpa-onnx`](https://github.com/k2-fsa/sherpa-onnx) release **`v2.0.3`** (Apache-2.0).
- **Native libraries (`arm64-v8a`)**: `libonnxruntime.so`, `libsherpa-onnx-c-api.so`, `libsherpa-onnx-cxx-api.so`, and `libsherpa-onnx-jni.so`, unpacked directly from `sherpa-onnx-2.0.3.aar` for AGP 9 library packaging.
- **INT4 `MatMulNBits` support**: Verified `com.microsoft.MatMulNBits` symbol in `libonnxruntime.so` so 4-bit quantized NeMo Parakeet Ultra models run natively on CPU without extra dependencies.
- **Bundled Silero VAD**: Packaged directly inside the app so voice activity detection works for every imported offline ASR model without separate user downloads.

## 2. Multi-Architecture Bundle Auto-Detection (`AsrModelInspector`)

When importing an archive (`.tar.bz2`, `.tbz2`, `.tar.gz`, `.tgz`, `.tar`, `.zip`) or extracted directory via SAF, `MyboardAsrModelRepository` validates every entry against zip-slip path traversal and delegates layout inspection to `AsrModelInspector`:

- **NeMo Transducer / Parakeet** (offline): Detects `encoder*.onnx`, `decoder*.onnx`, `joiner*.onnx`, and `tokens.txt` (including `.int4.onnx` / `.int8.onnx` and companion `.onnx.data` external tensor files).
- **Streaming & Offline Zipformer / Conformer Transducers**
- **Whisper** (encoder + decoder + tokens)
- **Moonshine** (preprocessor + encoder + uncached/cached decoders + tokens)
- **SenseVoice** & **NeMo CTC** (single model + tokens)

## 3. Zero-Wait Cold Start & Audio Pipeline

```text
Smartbar Mic Tap
  ├─ Foreground IME: MyboardAudioRecorder starts 16 kHz mono PCM AudioRecord immediately
  │    ├─ Streams RMS energy -> VoiceAmplitudeProcessor -> DotMatrixVisualizerController
  │    └─ While :ml loads ASR model -> buffers PCM chunks in order (no clipped opening words)
  └─ Isolated :ml: MyboardMlResidencyCoordinator prepares RAM -> MyboardAsrService loads bundle
       ├─ Once ready: drains buffered PCM chunks in order into Silero VAD + sherpa-onnx
       ├─ Emits partial/final transcripts over AIDL callback
       └─ VoiceTextFormatter joins text cleanly & pushes undo record for multi-step revert
```

Key resilience safeguards:
- **Stale async stop protection**: Session tokens ensure a delayed stop/cleanup from a previous session never terminates a newly started microphone session.
- **Slow finish drain**: Tapping Stop while the model is still finishing cold load drains buffered audio into the final decode rather than discarding speech or throwing false "No speech detected" errors.
- **Low-gain microphone adaptation**: `VoiceAmplitudeProcessor` adapts dynamically to quiet microphones so soft speech is neither misclassified as silence nor flatlined on the visualizer.

## 4. Dot-Matrix Sine Visualizer (`voice/visualizer/`)

- **`DotMatrixSineEngine`**: Renders crisp dot-matrix sine waves driven by smoothed RMS amplitude; collapses directly to a flat dotted baseline on silence.
- **`DotMatrixVisualizerController`**:
  - Enforces an **E Ink preset (4 FPS / 250 ms minimum frame interval)** during active speech.
  - Drops to **0 FPS** (cancels animation timers completely) whenever audio is silent or the voice bar is hidden, avoiding unnecessary battery drain or E Ink ghosting.

## 5. Multi-Step Undo & Smart Formatting

- **`VoiceTextFormatter`**: Normalizes internal repeated whitespace, trims preview tails, and inserts a leading space only when preceded by non-whitespace word text.
- **Multi-step Undo**: Every committed utterance segment pushes its character count onto a session undo stack inside `MyboardVoiceController`; tapping Undo reverts committed utterances sequentially all the way back to the session start.
