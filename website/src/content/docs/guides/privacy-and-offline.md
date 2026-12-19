---
title: Privacy & Offline Guarantees
description: How Myboard enforces zero network access, sensitive-field isolation, and explicit user control over local data.
---

Privacy in Myboard is enforced **structurally**—not by a privacy policy or a settings checkbox, but by build-time manifest constraints and runtime privacy gates.

## 1. Strictly Offline by Construction

In `app/src/main/AndroidManifest.xml`, Myboard explicitly strips the Android internet permission at manifest merge time:

```xml
<uses-permission android:name="android.permission.INTERNET" tools:node="remove"/>
```

Because the compiled APK has **no `INTERNET` permission**, Android's OS sandbox prevents the app and all bundled native libraries (`llama.cpp`, `sherpa-onnx`, ONNX Runtime) from opening network sockets.

- All dictionary lookups, compound splitting, spatial decoding, LLM forward passes, VAD, and speech recognition run **100% on-device**.
- Optional GGUF and ASR models are downloaded via your own browser and imported offline through Android's Storage Access Framework (SAF) into app-private storage (`filesDir/myboard/`).

## 2. Sensitive Input & Incognito Gate (`MyboardPrivacyGate`)

Whenever any of the following conditions is active:
- **Incognito mode** (`isIncognitoMode`)
- **Password field** (`KeyVariation.PASSWORD`, `PASSWORD`, `VISIBLE_PASSWORD`, `WEB_PASSWORD`)
- **No-personalized-learning flag** (`EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING`)

`MyboardPrivacyGate` enforces all five protections immediately:

1. **Predictions suppressed**: Stage 1 and Stage 2 immediately return empty suggestion lists and cancel pending debounce jobs.
2. **LLM KV cache flushed**: `clearKvCache()` clears the token sequence and cached logits inside the `:ml` process immediately.
3. **Spatial touch trace wiped**: The RAM-only `TouchTraceBuffer` is cleared and records zero coordinates.
4. **Personal learning disabled**: Zero writes occur to `PersonalLexiconStore` (not even pending counters).
5. **Voice dictation restricted**: Voice input is **hard-blocked** in password fields; in Incognito mode, audio buffers are zeroed immediately and diagnostics are suppressed.

## 3. Data Storage Summary

| Data Category | Where Stored | Retention & User Control |
| :--- | :--- | :--- |
| **Base DE+EN Dictionary** | Read-only APK asset (`bilingual_dict.bin.gz`) | Immutable; bundled at build time. |
| **Active-word tap coordinates** | RAM only (`TouchTraceBuffer`) | Cleared on every Space, punctuation, cursor move, completion, password field, or keyboard close. Never touches disk. |
| **Session autocorrect suppressions** | RAM only (`AutoCommitRevertTracker`) | Cleared when closing the keyboard or switching text fields. |
| **LLM KV cache** | RAM only (`:ml` process) | Flushed on password/incognito and freed on idle model unload. |
| **Personal learned & blocked words** | Local SQLite (`myboard_personal_lexicon.db`) | **Opt-in only** (default Off). Fully inspectable, searchable, exportable as TSV, individually deletable, and wipeable via **Clear all**. |
| **Imported GGUF / ASR models** | App-private `filesDir/myboard/` | Explicitly imported and deletable by the user in Settings. |
| **Optional diagnostic log** | Bounded local ring buffer | **Metadata only** (timings, RMS levels, VAD/IPC events). Never logs typed text, prompts, transcripts, or audio. Suppressed in private sessions and clearable in Settings. |

## 4. Process Isolation (`:ml`)

Both native ML services (`MyboardMlService` for `llama.cpp` and `MyboardAsrService` for `sherpa-onnx`) run inside a dedicated, private Android process (`android:process=":ml"`, `android:exported="false"`):
- Other apps cannot bind to `:ml`.
- If Android reclaims `:ml` under extreme memory pressure, the main keyboard (`FlorisImeService`) stays alive and falls back seamlessly to the sub-2 ms Stage 1 dictionary.
