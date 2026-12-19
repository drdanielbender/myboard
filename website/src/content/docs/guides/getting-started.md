---
title: Getting Started
description: How to install, enable, and configure Myboard on Android.
---

Myboard (`de.teamknowledge.myboard`) works out of the box for simultaneous **German + English** typing—no accounts, no cloud downloads, and no internet permission required.

## System Requirements

- **Android 8.0 (API 26) or newer** (`arm64-v8a` for on-device native ML runtimes).
- **4 GB RAM or more** recommended when running optional on-device LLM or ASR models (the base dictionary engine runs smoothly on any device in ~12 MB JVM heap).
- **Storage**:
  - Base app + bundled 253k-entry DE/EN binary trie: ~50 MB installed.
  - Optional GGUF language model (e.g. Gemma-3-270M Q4): ~240–255 MB.
  - Optional 4-bit Parakeet Ultra ASR package: ~353 MB.

## 1. Install & Enable Myboard

1. Install the Myboard APK (either built locally via Gradle/ADB or installed on your Android device).
2. Open the **Myboard** app and follow the Android setup prompts:
   - Enable **Myboard** under **System → Languages & input → On-screen keyboard**.
   - Switch the active input method to **Myboard**.
3. Choose your preferred keyboard layout (default is bilingual **QWERTZ**, with **QWERTY** supported as well).

## 2. Start Typing Immediately (No Model Setup Needed)

Even without importing any GGUF or ASR model, Myboard immediately gives you:

- Simultaneous **German + English** typing and autocorrection on one layout.
- Instant (<2 ms) umlaut restoration (`ubrigens` → `übrigens`, `fuer` → `für`, `strasse` → `Straße`), German noun capitalization (`haus` → `Haus` without overwriting valid English `gift`), 1- and 2-edit typo fixes (`frklappt` → `geklappt`), German compound reconstruction (`Tgerapieplatz` → `Therapieplatz`), and spatial touch-coordinate disambiguation.
- Highlighted Space/punctuation auto-commit with a one-tap verbatim **`keep`** chip and **1-step immediate Backspace revert**.
- All ergonomic `keyboard3` enhancements (spacebar cursor swipe, long-press `.` for `?`/`!`, top-row `1–0` number popups, and long-press Shift for Caps Lock).

## 3. Optional Upgrades in Settings

Open **Myboard Settings** to enable Myboard's optional local AI features:

| Settings Screen | What You Can Configure |
| :--- | :--- |
| **Word Predictions** | Toggle DE+EN engine, configure Space auto-commit mode, enable **Learn personal words**, manage **Learned Words**, and import an offline `.gguf` transformer model (Stage 2). |
| **Voice Transcription** | Enable local voice input, import an offline `sherpa-onnx` ASR archive (such as 4-bit Parakeet Ultra), tune VAD silence pauses, and configure `:ml` RAM residency policy. |
| **Dictionary → Myboard Learned Words** | Direct shortcut to inspect, search, add, delete, block, or import/export personal words. |

## Next Steps

- Learn how the two-stage prediction engine and auto-commit safety nets work in [Word Predictions & Autocorrect](/guides/word-predictions-and-correction/).
- Set up offline speech-to-text in [On-Device Voice Transcription](/guides/voice-transcription/).
- Explore shortcuts and hidden gestures in [Gestures, Popups & Ergonomics](/guides/keyboard-gestures-and-tips/).
