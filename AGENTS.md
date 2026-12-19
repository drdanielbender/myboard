# Myboard Agent Instructions

`Myboard` (`de.teamknowledge.myboard`, capitalized as `Myboard` in UI/branding) is a strictly offline fork of FlorisBoard based on upstream `main` (`keyboard3` / `k3lp`).

## Target Stack & Planned Features

- **Languages**: German + English (mixed/bilingual).
- **On-device Voice Transcription (ASR)**: `sherpa-onnx` (ONNX models such as Parakeet / Moonshine / Zipformer, supporting streaming).
- **Fine-Tuning Data Capture**: Voice audio clips paired with raw ASR transcript and final user-edited text (for later ASR fine-tuning).
- **On-device Transformer Word Prediction & Correction**: `llama.cpp` with GGUF small LLM / causal transformer models.

## Fork Isolation & Upstream-Merge Hygiene

Upstream FlorisBoard `main` is actively rewriting the core IME engine (`keyboard3`). To keep future merges/rebases from upstream manageable:

1. **Isolate myboard code**: Place all myboard-specific features (transformer word prediction/correction, on-device voice transcription, fine-tuning dataset capture, custom settings/export UI, native ML runtimes) in dedicated packages (`de.teamknowledge.myboard.*`) or dedicated Gradle modules (e.g., `:lib:myboard-*` included via `settings.gradle.kts`).
2. **Keep upstream touchpoints thin**: Only add minimal, well-delimited hook-ins inside upstream FlorisBoard files (such as `ImeController`, `NlpManager`, `ImeUiMode`, `ImeActions`, `PointerTracker`, and settings navigation). Prefer delegating immediately into myboard classes/interfaces rather than putting business logic inline in upstream files.
3. **Avoid gratuitous edits to upstream files**: Do not reformat, refactor, or rename upstream code outside the exact lines required for a hook-in (e.g., override `floris_app_name` in `strings_dont_translate.xml` rather than editing 30+ Crowdin translation files).
4. **Mark temporary `keyboard3` workarounds**: If adding a temporary patch for an upstream-missing `keyboard3` feature (e.g., spacebar cursor swipe in `PointerTracker`), keep it self-contained and mark it clearly with a `// MYBOARD-TEMP:` comment so it can be cleanly removed once upstream implements it. Document every `// MYBOARD-TEMP:` patch and its exact removal condition in `UPSTREAM_PATCHES.md`, and consult `UPSTREAM_PATCHES.md` whenever merging or rebasing upstream `main`.

## Privacy & Offline Invariants

- **No network access**: Never remove `<uses-permission android:name="android.permission.INTERNET" tools:node="remove"/>` in `app/src/main/AndroidManifest.xml`. All inference (`llama.cpp`, `sherpa-onnx`) and model loading must operate strictly on-device.
- **Respect sensitive input**: Never log, store, or train on text or audio when `KeyVariation.PASSWORD` (or other sensitive/password editor attributes) or `isIncognitoMode` is active.
- **Explicit user control over dataset capture**: Saving audio and text pairs for fine-tuning must be opt-in/toggleable, stored locally, and inspectable/deletable/exportable by the user.

## Documentation & Delivery Workflow

- **Keep documentation in sync**: For every feature or behavior change, update and/or extend the documentation in `website/` (Astro + Starlight static HTML site, verifying `npm --prefix website run build`), along with `UPSTREAM_PATCHES.md` and `docs/` where applicable, so the docs always reflect the current version accurately.
- **Commit and push**: Commit and push completed changes (including their documentation updates) to `origin/myboard`.

## Build Environment Notes

- Targets `arm64-v8a` in `lib/native/build.gradle.kts` for local builds.
- Uses FlorisBoard `main`'s toolchain (`buildTools 36.0.0`, `NDK 29`, `CMake 4.1.2+`, `Rust 1.93`).
- Use `ANDROID_USER_HOME=$HOME/.android` when building debug APKs so Gradle signs with `$HOME/.android/debug.keystore` (matching installed devices).
- Always build and install the debug APK via wireless ADB (`$HOME/Android/Sdk/platform-tools/adb install -r app/build/outputs/apk/debug/app-debug.apk`) when finishing a task.
