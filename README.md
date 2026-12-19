# Myboard

**Myboard** (`de.teamknowledge.myboard`) is a strictly offline, bilingual (**German + English**) Android keyboard with on-device transformer word prediction/correction and on-device voice transcription.

Myboard is a fork of **[FlorisBoard](https://github.com/florisboard/florisboard)** based on upstream `main` (`keyboard3` / `k3lp`, forked from commit `5e84280`). All Myboard-specific functionality is isolated in `de.teamknowledge.myboard.*` packages and dedicated Gradle modules (`:lib:myboard-llm`, `:lib:myboard-asr`), with minimal, documented touchpoints inside upstream FlorisBoard files (see [UPSTREAM_PATCHES.md](UPSTREAM_PATCHES.md)).

---

## Privacy & Offline Architecture

- **Zero network access by construction**: `android.permission.INTERNET` is explicitly removed at manifest merge time (`tools:node="remove"` in `app/src/main/AndroidManifest.xml`). Every dictionary lookup, transformer forward pass, speech-to-text decode, and model import runs 100% on-device.
- **Process-isolated ML runtime (`:ml`)**: Native `llama.cpp` and `sherpa-onnx` engines run inside a private, non-exported `:ml` Android service process (`android:exported="false"`), keeping the main `FlorisImeService` responsive and resilient even under low-memory conditions.
- **Sensitive input & incognito protection (`MyboardPrivacyGate`)**:
  - Password fields (`KeyVariation.PASSWORD` and sensitive editor attributes), `flagNoPersonalizedLearning`, and Incognito mode immediately suppress predictions and flush the in-memory LLM KV cache.
  - Voice dictation is hard-blocked in password fields; in Incognito mode, audio buffers are zeroed immediately with zero disk retention or logging.
- **Metadata-only diagnostics**: The optional in-app Voice & ML diagnostic log records only technical timings, audio RMS, VAD, and IPC events—never typed text, prompts, transcripts, or audio.

---

## Implemented Features

### 1. On-Device Bilingual Word Prediction & Correction (DE + EN)
A two-stage hybrid engine combining instant dictionary correction with an optional on-device causal transformer (see [docs/word-prediction-and-correction.md](docs/word-prediction-and-correction.md) for the full design and scoring math):

- **Simultaneous German + English typing**: Type in German, English, or code-switched sentences on a single layout without switching languages. `SentenceLanguageDetector` maintains a rolling 20-word language bias (`DE`, `EN`, or `BOTH`).
- **Stage 1 — Fast in-process bilingual dictionary (<2 ms)**:
  - Bundled compressed German & English frequency wordlists (`de_freq.tsv.gz`, `en_freq.tsv.gz`).
  - German orthography folding (`ae`/`oe`/`ue`/`ss` ↔ `ä`/`ö`/`ü`/`ß`, diacritic stripping, and German noun capitalization without clobbering valid lowercase English words).
  - Physical QWERTZ/QWERTY key-proximity weighted Damerau-Levenshtein 1-edit & 2-edit typo correction, apostrophe insertion, and prefix completions.
- **Stage 2 — On-device `llama.cpp` GGUF transformer (`:lib:myboard-llm`)**:
  - Pinned `llama.cpp` C++ submodule with `arm64-v8a` NEON + `dotprod` + `fp16` support.
  - Incremental KV-cache prefix reuse and rollback (`llama_memory_seq_rm`) so normal typing evaluates only newly typed words.
  - Mid-word contextual prefix injection and candidate reranking, plus post-space next-word prediction.
  - **Contextual real-word error correction**: General Bayesian noisy-channel override catches adjacent-key and umlaut slips that happen to form another valid word (e.g., `"now I want then"` → `"them"`, `"Ich bin mit sicher"` → `"mir"`).
- **Non-intrusive auto-commit & safety nets**:
  - Configurable Space/punctuation/Enter auto-commit (`Off`, high-confidence typo fixes, or most-likely word).
  - Highlighted auto-commit candidate chip in the Smartbar paired with a one-tap verbatim `keep` chip.
  - **1-step immediate Backspace revert** restores the original typed word and suppresses re-correction for that word in the current text field.
- **E Ink & low-RAM optimizations**:
  - Configurable debounce (`50–250 ms`), top-3 visible diff suppression to avoid redundant Smartbar redraws, `mmap` without `mlock`, configurable CPU threads & context window (`n_ctx`), and automatic idle / `onTrimMemory` unloading.
  - Transparent fallback to dictionary-only mode whenever no GGUF model is loaded or `:ml` is unloaded.

### 2. On-Device Voice Transcription / ASR (`:lib:myboard-asr`)
Local, offline speech-to-text powered by `sherpa-onnx` and bundled **Silero VAD**:

- **Multi-architecture `sherpa-onnx` bundle auto-detection**: Supports NeMo Transducer / Parakeet (`INT4` `MatMulNBits` & `INT8`, with or without external `.onnx.data` weights), Offline & Streaming Zipformer/Conformer Transducers, Whisper, Moonshine, SenseVoice, and NeMo CTC.
- **4-bit Parakeet Ultra single-package support**: Direct download link for the single-archive 4-bit Parakeet Ultra package (`drdanielbender/sherpa-onnx-nemo-parakeet-ultra-4bit`, ~353 MB) covering simultaneous **DE + EN** (+ 23 European languages) with automatic punctuation and capitalization, alongside INT8 package options.
- **Zero-wait cold start**: Tapping the Smartbar mic starts 16 kHz `AudioRecord` capture immediately in the foreground IME process while `:ml` loads the ASR model concurrently; buffered PCM frames drain into VAD/ASR once ready so opening syllables are not clipped.
- **Compact Smartbar dictation bar & dot-matrix sine visualizer**:
  - Replaces the Smartbar row at exact Smartbar height (zero keyboard jump), keeping the keyboard usable underneath for instant edits and punctuation.
  - Ultra-lightweight **dot-matrix sine-wave audio visualizer** with adaptive mic-gain normalization, instant voice onset, direct collapse to a flat dotted line on pauses (0 FPS during silence/hidden state), and an E Ink low-refresh preset.
  - **Smart text joining & multi-step undo**: `VoiceTextFormatter` handles spacing and punctuation against surrounding text; tap Undo repeatedly to revert committed utterances back to session start.
  - Configurable VAD utterance pause, auto-stop silence timeout, CPU thread count, idle unload timeout, and language hint.
- **Shared `:ml` RAM residency coordinator (`MyboardMlResidencyCoordinator`)**:
  - Automatically enforces mutual exclusion between LLM and ASR on `≤6 GB` RAM devices while allowing co-residency on `>6 GB` devices (user-overridable in Settings).

### 3. Offline Model Management & Live Integration Visualization
Dedicated **Word Predictions** and **Voice Transcription** settings screens for strictly offline model provisioning via Android's Storage Access Framework (SAF):

- **Package & model import**: Import `.tar.bz2` / `.tar.gz` / `.tar` / `.zip` ASR archives (with zip-slip path validation), extracted ASR folders, or `.gguf` LLM files directly into app-private storage (`filesDir/myboard/`).
- **Live Material 3 model integration card**:
  - Real-time 4-stage pipeline (`Open` → `Extract`/`Copy` → `Verify` → `Install`), smooth determinate percentage & MB progress bar, and active file name telemetry.
  - Verified completion card displaying quantization/architecture/size badges, verified component checklist (e.g., `Encoder · Decoder · Joiner · Tokens` or `GGUF Header`), and one-tap **Load into :ml now** with live loading feedback.
  - Enhanced installed-model cards with `NEW` integration highlight, active/standby/loading/ready runtime pills, and a 2-step empty-state setup guide.

### 4. `keyboard3` Usability & Ergonomics Enhancements
Isolated `keyboard3` improvements tracked in [UPSTREAM_PATCHES.md](UPSTREAM_PATCHES.md) so temporary workarounds can be cleanly retired as upstream FlorisBoard evolves:

- **Spacebar cursor swipe** (`W1`): Slide horizontally on the spacebar to move the text cursor.
- **Minimal-diff text commits** (`W2`): Trims unchanged UTF-16 prefixes/suffixes on surrogate-safe boundaries so consecutive emojis do not collapse or stretch `ReplacementSpan`s in apps like WhatsApp.
- **Reliable Backspace & emoji-picker tap tolerance** (`W3`): Refreshes surrounding text during continuous backspacing past the initial context window and adds touch-slop tolerance to compact key buttons.
- **Period punctuation & top-row number long-press popups** (`W4`): Long-press `.` for `?` (default, bottom-right anchored), `!` to its left, and a bounded multi-row punctuation grid; long-press the top letter row for `1–0` defaults ahead of umlauts/accents when the dedicated number row is off.
- **Persistent Smartbar collapsed state** (`W6`): Preserves user-collapsed Smartbar preference across suggestion updates.
- **Long-press Shift for Caps Lock** (`W8`): Hold Shift to engage Caps Lock with haptic feedback and a subtle Caps Lock corner hint on the Shift key.

---

## Roadmap

- **Opt-In Fine-Tuning Data Capture**: Local, user-controlled capture of voice audio clips paired with raw ASR transcripts and final user-edited text for personal offline ASR fine-tuning (strictly opt-in, inspectable/deletable/exportable, and disabled in password/sensitive/incognito modes).

---

## Project Structure

| Module / Path | Purpose |
| :--- | :--- |
| `app/src/main/kotlin/de/teamknowledge/myboard/` | Bilingual dictionary & hybrid NLP engine, voice controller & dot-matrix visualizer, `:ml` residency coordinator, diagnostics, settings UI, and `keyboard3` helpers |
| `:lib:myboard-llm` | Native `llama.cpp` C++/JNI runtime (pinned git submodule) and isolated `:ml` AIDL service (`MyboardMlService`) |
| `:lib:myboard-asr` | `sherpa-onnx` + Silero VAD runtime, bundle layout inspector, and isolated `:ml` AIDL service (`MyboardAsrService`) |
| [docs/word-prediction-and-correction.md](docs/word-prediction-and-correction.md) | Detailed technical specification of the hybrid prediction & contextual correction pipeline |
| [UPSTREAM_PATCHES.md](UPSTREAM_PATCHES.md) | Registry of all temporary `// MYBOARD-TEMP:` patches and permanent fork touchpoints for upstream merges |
| `website/` | Astro + Starlight static HTML documentation site (`npm --prefix website run build`) covering user guides, architecture, and upstream provenance |

---

## Building from Source

### Prerequisites
- Android SDK with `buildTools 36.0.0`, **NDK 29**, and **CMake 4.1.2+**
- **Rust 1.93+** (with `aarch64-linux-android` target for FlorisBoard's `:lib:native`)
- Local builds target `arm64-v8a`.

### Clone, Test, and Build
```bash
git clone --recurse-submodules <repo-url>
cd myboard

# Run Myboard JVM unit tests
./gradlew :lib:myboard-asr:testDebugUnitTest :app:testDebugUnitTest --tests "de.teamknowledge.myboard.*"

# Build debug APK
./gradlew :app:assembleDebug

# Install via ADB
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

## License & Acknowledgments

Myboard is licensed under the **Apache License 2.0** (see [LICENSE](LICENSE)), matching upstream FlorisBoard.

Built on and powered by:
- **[FlorisBoard](https://github.com/florisboard/florisboard)** — upstream open-source Android keyboard (`keyboard3` / `k3lp`)
- **[llama.cpp](https://github.com/ggml-org/llama.cpp)** — on-device GGUF transformer inference
- **[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)** & **ONNX Runtime** — on-device speech recognition
- **[Silero VAD](https://github.com/snakers4/silero-vad)** — lightweight voice activity detection (MIT)
- Open-licensed German and English frequency wordlists (see `app/src/main/assets/myboard/dict/ATTRIBUTION.md`)
