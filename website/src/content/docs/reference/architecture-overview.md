---
title: System Architecture
description: Process model, Gradle modules, :ml RAM residency coordinator, and package map for Myboard.
---

Myboard separates latency-critical typing from heavyweight ML inference across two Android processes so typing never stutters—even when loading a 250 MB language model or 350 MB speech recognizer on a 4 GB RAM device.

## Two-Process Architecture

<div class="diagram-box" role="img" aria-label="Myboard two-process architecture showing main IME process and isolated :ml service process">
  <svg viewBox="0 0 760 320" width="760" height="320" xmlns="http://www.w3.org/2000/svg" font-family="system-ui, sans-serif">
    <!-- Main IME Process -->
    <rect x="16" y="16" width="340" height="288" rx="12" fill="none" stroke="currentColor" stroke-opacity="0.35" stroke-width="1.5"/>
    <text x="32" y="42" font-size="13" font-weight="700" fill="currentColor">Main IME Process (FlorisImeService)</text>

    <rect x="32" y="58" width="308" height="44" rx="8" fill="currentColor" fill-opacity="0.06" stroke="currentColor" stroke-opacity="0.25"/>
    <text x="44" y="77" font-size="12" font-weight="600" fill="currentColor">keyboard3 UI &amp; PointerTracker</text>
    <text x="44" y="93" font-size="11" fill="currentColor" fill-opacity="0.75">TouchGeometryExtractor · SpatialTouchTrace (RAM)</text>

    <rect x="32" y="114" width="308" height="54" rx="8" fill="currentColor" fill-opacity="0.06" stroke="currentColor" stroke-opacity="0.25"/>
    <text x="44" y="133" font-size="12" font-weight="600" fill="currentColor">Stage 1 NLP (&lt; 2 ms in-process)</text>
    <text x="44" y="149" font-size="11" fill="currentColor" fill-opacity="0.75">CompactWordTrie (253k DE+EN) · GermanCompoundSplitter</text>
    <text x="44" y="162" font-size="11" fill="currentColor" fill-opacity="0.75">PersonalLexiconOverlay · AutoCommitRevertTracker</text>

    <rect x="32" y="180" width="308" height="48" rx="8" fill="currentColor" fill-opacity="0.06" stroke="currentColor" stroke-opacity="0.25"/>
    <text x="44" y="199" font-size="12" font-weight="600" fill="currentColor">MyboardVoiceController &amp; AudioRecord</text>
    <text x="44" y="216" font-size="11" fill="currentColor" fill-opacity="0.75">16 kHz capture · Cold-start PCM buffer · Sine visualizer</text>

    <rect x="32" y="240" width="308" height="48" rx="8" fill="currentColor" fill-opacity="0.06" stroke="currentColor" stroke-opacity="0.25"/>
    <text x="44" y="259" font-size="12" font-weight="600" fill="currentColor">MyboardPrivacyGate &amp; ResidencyCoordinator</text>
    <text x="44" y="276" font-size="11" fill="currentColor" fill-opacity="0.75">Password/Incognito gate · LLM/ASR RAM policy</text>

    <!-- AIDL Arrows -->
    <line x1="356" y1="140" x2="418" y2="112" stroke="currentColor" stroke-width="1.5" stroke-dasharray="4 3"/>
    <line x1="356" y1="204" x2="418" y2="220" stroke="currentColor" stroke-width="1.5" stroke-dasharray="4 3"/>
    <text x="364" y="114" font-size="10" font-weight="600" fill="currentColor">AIDL</text>
    <text x="364" y="232" font-size="10" font-weight="600" fill="currentColor">AIDL</text>

    <!-- :ml Process -->
    <rect x="420" y="16" width="324" height="288" rx="12" fill="none" stroke="currentColor" stroke-opacity="0.35" stroke-width="1.5"/>
    <text x="436" y="42" font-size="13" font-weight="700" fill="currentColor">Isolated :ml Process (exported=false)</text>

    <rect x="436" y="64" width="292" height="96" rx="8" fill="currentColor" fill-opacity="0.06" stroke="currentColor" stroke-opacity="0.25"/>
    <text x="448" y="84" font-size="12" font-weight="600" fill="currentColor">MyboardMlService (:lib:myboard-llm)</text>
    <text x="448" y="102" font-size="11" fill="currentColor" fill-opacity="0.75">llama.cpp JNI (arm64 NEON + dotprod + fp16)</text>
    <text x="448" y="118" font-size="11" fill="currentColor" fill-opacity="0.75">mmap GGUF · Incremental KV cache (seq 0)</text>
    <text x="448" y="134" font-size="11" fill="currentColor" fill-opacity="0.75">Top-1024 prefix/fuzzy scan · 115 ms deadline</text>
    <text x="448" y="150" font-size="11" fill="currentColor" fill-opacity="0.75">Idle auto-unload (default 60 s)</text>

    <rect x="436" y="178" width="292" height="106" rx="8" fill="currentColor" fill-opacity="0.06" stroke="currentColor" stroke-opacity="0.25"/>
    <text x="448" y="198" font-size="12" font-weight="600" fill="currentColor">MyboardAsrService (:lib:myboard-asr)</text>
    <text x="448" y="216" font-size="11" fill="currentColor" fill-opacity="0.75">sherpa-onnx v2.0.3 + ONNX Runtime (MatMulNBits)</text>
    <text x="448" y="232" font-size="11" fill="currentColor" fill-opacity="0.75">Bundled Silero VAD (segment gating)</text>
    <text x="448" y="248" font-size="11" fill="currentColor" fill-opacity="0.75">Parakeet INT4/INT8, Zipformer, Whisper, Moonshine</text>
    <text x="448" y="264" font-size="11" fill="currentColor" fill-opacity="0.75">Idle auto-unload (default 30 s)</text>
  </svg>
</div>

### Why Isolate `:ml`?
- **Crash & OOM resilience**: If Android kills `:ml` under memory pressure, the keyboard stays up and serves Stage 1 predictions seamlessly.
- **Clean initialization**: `FlorisApplication` detects the `:ml` process early in `onCreate()` and `onConfigurationChanged()` to skip heavyweight IME/theme/Compose initialization inside `:ml`.
- **Memory reclamation**: When a model unloads or `:ml` exits, the OS reclaims native heap and `mmap` pages cleanly.

## Shared `:ml` RAM Residency (`MyboardMlResidencyCoordinator`)

Running a ~250 MB GGUF LLM and a ~350 MB ASR model simultaneously can exceed memory budgets on 4–6 GB Android phones. `MyboardMlResidencyCoordinator` manages residency using three modes:

| Policy | Behavior |
| :--- | :--- |
| **`auto`** *(default)* | Enforces **mutual exclusion** on devices with `≤ 6 GB` total RAM (loading ASR unloads LLM first; loading LLM waits until voice is inactive and unloads ASR). Allows **co-residency** on devices with `> 6 GB` total RAM. |
| **`exclusive`** | Always keeps at most one native ML runtime resident in `:ml`. |
| **`co_resident`** | Allows LLM and ASR to stay loaded together regardless of device RAM. |

## Gradle Modules & Package Layout

| Module / Directory | Responsibility |
| :--- | :--- |
| `app/src/main/kotlin/de/teamknowledge/myboard/nlp/` | `CompactWordTrie`, `BilingualDictionaryEngine`, `GermanCompoundSplitter`, `GermanFolding`, `KeyProximity`, `SpatialTouchTrace`, `PersonalLexicon`, `PersonalLexiconStore`, `SentenceLanguageDetector`, `MyboardTransformerSuggestionProvider`, `AutoCommitRevertTracker`, `MyboardPrivacyGate`, `MyboardTextContext`, `MyboardModelRepository`, `SmartbarSwitchPolicy` |
| `app/src/main/kotlin/de/teamknowledge/myboard/ime/` | Isolated `keyboard3` helpers: `SpacebarSwipeHandler`, `MinimalTextEdit`, `BackspaceContextHelper`, `LongPressPopupAugmenter`, `ShiftLongPressHandler`, `BackspaceSyncGuard`, `TouchGeometryExtractor` |
| `app/src/main/kotlin/de/teamknowledge/myboard/emoji/` | Offline bilingual (DE + EN) emoji search: `MyboardEmojiSearchIndex`, `MyboardEmojiSearchQueryState`, `MyboardEmojiSearchLayout` |
| `app/src/main/kotlin/de/teamknowledge/myboard/voice/` | `MyboardVoiceController`, `MyboardAudioRecorder`, `VoiceTextFormatter`, `MyboardVoiceSmartbar`, `MyboardAsrModelRepository`, `visualizer/` (dot-matrix sine engine & E Ink frame pacing) |
| `app/src/main/kotlin/de/teamknowledge/myboard/ml/` | `MyboardMlResidencyCoordinator`, `ModelImportProgress` |
| `app/src/main/kotlin/de/teamknowledge/myboard/settings/` | `MyboardAiPrefs`, `MyboardAiSettingsScreen`, `MyboardLearnedWordsScreen`, `MyboardVoiceSettingsScreen`, `MyboardModelIntegrationComponents` |
| `app/src/main/kotlin/de/teamknowledge/myboard/diagnostics/` | `MyboardDiagnosticLog` (metadata-only bounded ring buffer) |
| `:lib:myboard-llm` | Pinned `llama.cpp` C++ submodule (`51b2562cd`), `myboard_llm_jni.cpp`, AIDL contracts, `MyboardMlService`, `MyboardLlmClient` |
| `:lib:myboard-asr` | Vendored `sherpa-onnx v2.0.3` + Silero VAD, `AsrModelInspector`, `MyboardAsrService`, `MyboardAsrClient` |
| `utils/build_myboard_dict.py` | Reproducible offline dictionary blender & MBT1 binary trie compiler |
| `website/` | This Astro + Starlight static HTML documentation site |
