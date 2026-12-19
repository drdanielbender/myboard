---
title: On-Device Voice Transcription
description: Local speech-to-text powered by sherpa-onnx, Silero VAD, and 4-bit Parakeet Ultra.
---

Myboard includes a built-in, 100% offline speech-to-text engine (`:lib:myboard-asr`) powered by **`sherpa-onnx` v2.0.3** and bundled **Silero VAD**. Audio never leaves your device.

## Key Capabilities

- **Zero-wait cold start**: Tapping the Smartbar microphone immediately starts 16 kHz audio capture (`AudioRecord`) in the IME process while the `:ml` process loads the ASR model in parallel. Buffered audio drains in order once the model is ready, preventing clipped opening syllables.
- **Compact Smartbar dictation bar**: Replaces the Smartbar row at exact Smartbar height (zero keyboard resize jump), keeping the keyboard underneath usable for punctuation or manual edits.
- **Dot-matrix sine-wave visualizer**: Displays responsive live microphone energy with adaptive gain normalization, immediate voice onset, flat dotted line during pauses (0 FPS when silent/hidden), and an E Ink low-refresh preset (4 FPS / 250 ms minimum frame spacing).
- **Smart text joining & multi-step undo**: `VoiceTextFormatter` automatically inserts leading spaces where needed against surrounding text and normalizes internal whitespace. Tap **Undo** repeatedly to revert committed utterances step-by-step back to the start of the dictation session.
- **Multi-architecture model support**: Automatically detects and configures:
  - **NeMo Transducer / Parakeet** (`INT4` `MatMulNBits` and `INT8`, with or without external `.onnx.data` weights)
  - **Offline & Streaming Zipformer / Conformer Transducers**
  - **Whisper**, **Moonshine**, **SenseVoice**, and **NeMo CTC**

## Recommended Model: 4-bit Parakeet Ultra

For bilingual **German + English** dictation (plus 23 additional European languages) with automatic punctuation and capitalization:

- **Package**: `drdanielbender/sherpa-onnx-nemo-parakeet-ultra-4bit` (~353 MB single archive)
- **Quantization**: 4-bit `MatMulNBits` ONNX Runtime weights (verified symbol support in Myboard's bundled `libonnxruntime.so`)

## Setting Up Voice Transcription

1. Open **Settings → Voice Transcription**.
2. Tap the **Download** link for the 4-bit Parakeet Ultra archive (or another compatible `sherpa-onnx` bundle) in your browser.
3. Return to **Settings → Voice Transcription** and tap **Import ASR archive** (supports `.tar.bz2`, `.tbz2`, `.tar.gz`, `.tgz`, `.tar`, `.zip`) or **Import extracted folder**.
4. Watch the live 4-stage integration card (`Open → Extract → Verify → Install`), which validates paths against zip-slip traversal and verifies required ONNX components (`Encoder · Decoder · Joiner · Tokens`).
5. Tap **Load into :ml now** to verify startup, then tap the microphone icon in the Smartbar to dictate (granting `RECORD_AUDIO` permission on first use).

## Voice Settings & RAM Sharing

Under **Settings → Voice Transcription**, you can customize:

| Setting | Default | Purpose |
| :--- | :---: | :--- |
| **Voice transcription enabled** | On | Routes the Smartbar mic to Myboard's local ASR engine (falls back to external Android voice IME if disabled). |
| **CPU threads** | `2` (`1–6`) | Controls ONNX Runtime inference threads in `:ml`. |
| **VAD utterance pause** | `350 ms` | Minimum continuous silence before Silero VAD commits a spoken utterance segment. |
| **Auto-stop silence timeout** | `8 s` (`0` = Off) | Automatically stops recording after continuous silence. |
| **Idle auto-unload** | `30 s` | Unloads the ASR model from `:ml` after dictation finishes to reclaim RAM. |
| **Language hint** | `auto` | Optional `auto` / `de` / `en` hint for models such as Whisper or SenseVoice. |
| **`:ml` RAM residency policy** | `auto` | `auto` enforces mutual exclusion between LLM and ASR on `≤ 6 GB` RAM devices and allows co-residency on `> 6 GB` devices; overrideable to `exclusive` or `co_resident`. |

## Privacy Behavior During Dictation

- **Password fields**: Voice dictation is **hard-blocked** whenever a password field is focused.
- **Incognito mode**: Dictation still works locally if needed, while audio buffers are wiped immediately and diagnostic logging is suppressed.
- **Diagnostics**: The optional in-app Voice & ML diagnostic log records only technical metadata (timings, audio RMS levels, VAD state, IPC status)—never transcripts or raw audio.
