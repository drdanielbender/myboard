---
title: Origin & Upstream FlorisBoard
description: Where Myboard comes from, the exact upstream FlorisBoard version and commit it is built on, and how fork hygiene is maintained.
---

Myboard did not start from scratch: it is a focused, strictly offline fork of **[FlorisBoard](https://github.com/florisboard/florisboard)**—one of the best open-source Android keyboards—built directly on FlorisBoard's next-generation `main` branch (**`keyboard3` / `k3lp`**).

## Upstream Version & Exact Base Commit

| Property | Value |
| :--- | :--- |
| **Upstream repository** | [`florisboard/florisboard`](https://github.com/florisboard/florisboard) (`upstream/main`) |
| **Upstream architecture** | `keyboard3` / `k3lp` (FlorisBoard 0.6 next-gen rewrite) |
| **Upstream version baseline** | `0.6.0-alpha02` (`projectVersionCode = 119`) |
| **Exact forked commit** | `5e84280e09eae7156f20bca74e5c7e84c5b34053` *(2026-11-18 — "Use coil to display clipboard media items (#3378)")* |
| **Myboard package ID** | `de.teamknowledge.myboard` |
| **License** | **Apache License 2.0** (matching upstream FlorisBoard) |
| **Android SDK targets** | `minSdk = 26` (Android 8.0), `targetSdk = 37`, `compileSdk = 37` |

### Why Fork FlorisBoard `main` (`keyboard3`)?

1. **Modern Compose + `k3lp` foundation**: FlorisBoard's `keyboard3` rewrite replaces legacy layout/rendering code with a clean Jetpack Compose + `Snygg` stylesheet architecture and normalized touch-layer geometry (`TouchKeyboard` / `PointerTracker`).
2. **Real-world bilingual + offline ML needs**: Upstream `keyboard3` is still actively rebuilding core IME plumbing and does not ship an offline bilingual DE+EN dictionary, on-device `llama.cpp` word prediction/contextual correction, or on-device `sherpa-onnx` speech-to-text.
3. **Strict offline guarantees**: Myboard adds a dedicated, zero-internet ML stack tailored for 4 GB RAM and E Ink Android devices while keeping all upstream FlorisBoard strengths (themes, clipboard manager, emoji/media panel, Snygg styling, layout flexibility).

---

## Fork Isolation & Upstream-Merge Hygiene

Because upstream FlorisBoard `main` is actively evolving `keyboard3`, Myboard follows four strict isolation rules (documented in `AGENTS.md` and `UPSTREAM_PATCHES.md`) so future merges or rebases from `upstream/main` stay predictable:

1. **Dedicated packages & Gradle modules**: All Myboard-specific features live under `de.teamknowledge.myboard.*` and dedicated modules (`:lib:myboard-llm`, `:lib:myboard-asr`) plus `utils/` and `website/`.
2. **Thin upstream touchpoints**: Upstream FlorisBoard files (`ImeController`, `NlpManager`, `PointerTracker`, `Routes`, `DictionaryScreen`, etc.) only contain minimal, clearly delimited hook-ins that delegate immediately into Myboard classes.
3. **No gratuitous upstream edits**: Upstream files are never reformatted, renamed, or refactored outside required hook-in lines (for example, `floris_app_name` is overridden in `strings_dont_translate.xml` rather than editing 30+ Crowdin translation files).
4. **Explicitly tracked temporary workarounds (`// MYBOARD-TEMP:`)**: Any workaround for an upstream-missing `keyboard3` capability is tagged with `// MYBOARD-TEMP:` and registered in `UPSTREAM_PATCHES.md` with its exact removal condition.

---

## Registry of Temporary `keyboard3` Patches (`W1`–`W12`)

Every temporary workaround in upstream FlorisBoard files is tracked for clean retirement once upstream implements the equivalent feature:

| ID | Summary | Primary Upstream Touchpoints |
| :---: | :--- | :--- |
| **W1** | Spacebar horizontal cursor swipe | `PointerTracker.kt` |
| **W2** | Surrogate-safe minimal-diff `replaceText` (fixes consecutive emoji spans) | `ImeEditor.kt`, `ImeController.kt` |
| **W3** | Continuous Backspace context refresh & emoji-picker Backspace tap tolerance | `ImeController.kt`, `ImeKeyButton.kt` |
| **W4** | `.` punctuation popup (`?` default, `!` left) & top-row `1–0` default popups | `TouchModel.kt`, `LongPress.kt` |
| **W5** | `keyboard3` suggestion plumbing, `emitCompletion`, Space/punctuation auto-commit & 1-step Backspace revert | `ImeController.kt`, `ImeEditor.kt` |
| **W6** | Persistent Smartbar collapsed state & auto-commit candidate pill highlight | `Smartbar.kt`, `CandidatesRow.kt` |
| **W7** | On-device voice mic routing & text commit/undo bridge | `ImeController.kt` |
| **W8** | Long-press Shift for Caps Lock & Shift corner hint | `PointerTracker.kt`, `ImeController.kt`, `TouchModel.kt`, `ImeKeyboardBox.kt` |
| **W9** | Inline-autocomplete Backspace reconciliation, shared context refill, and atomic selection sync | `ImeController.kt`, `ImeEditor.kt` |
| **W10** | RAM-only spatial touch-coordinate tap trace capture before `emit()` | `PointerTracker.kt`, `ImeController.kt` |
| **W11** | Offline bilingual (DE + EN) Emoji Search in `MediaInputLayout` with non-focus-stealing `EmitInterceptor` input | `MediaInputLayout.kt` |
| **W12** | Trim ordinary spaces before typed punctuation after verifying the live cursor and text | `ImeController.kt`, `ImeEditor.kt` |

## Permanent Fork Touchpoints

Beyond the temporary `keyboard3` patches, Myboard maintains these intentional, permanent fork differences:

- **Offline invariant**: `<uses-permission android:name="android.permission.INTERNET" tools:node="remove"/>` in `app/src/main/AndroidManifest.xml`.
- **Branding & Package ID**: `de.teamknowledge.myboard`, `Myboard` app name, and neutral Enter key styling across bundled day/night/pure-night themes.
- **On-device ML modules**: `:lib:myboard-llm` (`llama.cpp` submodule pinned at `51b2562cd`), `:lib:myboard-asr` (`sherpa-onnx v2.0.3` + Silero VAD), `FlorisApplication` `:ml` process early-return guard, and Myboard Settings routes (`Word Predictions`, `Learned Words`, `Voice Transcription`).

## Planned Roadmap

- **Opt-In Fine-Tuning Data Capture**: Local, user-controlled recording of voice audio clips paired with raw ASR transcripts and final user-edited text for personal offline ASR fine-tuning (strictly opt-in, inspectable, deletable, exportable, and disabled in password/sensitive/incognito modes).
