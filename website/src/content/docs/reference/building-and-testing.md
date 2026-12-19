---
title: Building, Testing & Contributing
description: Toolchain prerequisites, rebuilding the bilingual dictionary, running unit tests, building signed APKs, and building this documentation site.
---

## Prerequisites

Myboard uses upstream FlorisBoard `main`'s native toolchain:

- **Android SDK** with `compileSdk = 37`, `buildTools 36.0.0`
- **Android NDK 29** & **CMake 4.1.2+**
- **Rust 1.93+** with `aarch64-linux-android` target (for FlorisBoard's `:lib:native`)
- **Python 3** (optional, only if regenerating the bundled DE+EN dictionary & MBT1 trie)
- **Node.js 20+ & npm** (optional, only for building this documentation site in `website/`)

Local builds target **`arm64-v8a`** (configured in `lib/native/build.gradle.kts` and `lib/myboard-llm/build.gradle.kts`).

## 1. Clone with Submodules

Myboard pins `llama.cpp` as a git submodule under `lib/myboard-llm/third_party/llama.cpp`:

```bash
git clone --recurse-submodules https://github.com/drdanielbender/myboard.git
cd myboard
```

If already cloned without submodules:

```bash
git submodule update --init --recursive
```

## 2. Run Unit Tests

```bash
# Run all Myboard NLP, voice, IME, and diagnostics unit tests
./gradlew :lib:myboard-asr:testDebugUnitTest :app:testDebugUnitTest --tests "de.teamknowledge.myboard.*"

# Run the entire app JVM unit test suite
./gradlew :app:testDebugUnitTest
```

## 3. Build & Install the Debug APK

Set `ANDROID_USER_HOME=$HOME/.android` so Gradle signs with your standard `$HOME/.android/debug.keystore` matching existing device installs:

```bash
ANDROID_USER_HOME=$HOME/.android ./gradlew :app:assembleDebug

# Install via USB or wireless ADB
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

For a smaller optimized local release build:

```bash
./gradlew :app:assembleLocalRelease
```

## 4. Rebuilding the Bundled DE+EN Dictionary & Binary Trie

`utils/build_myboard_dict.py` reproduces `de_freq.tsv.gz`, `en_freq.tsv.gz`, and the precompiled `bilingual_dict.bin.gz` (MBT1 flat-array trie) from Leipzig Corpora, OpenSubtitles FrequencyWords, and AOSP LatinIME wordlists, and runs built-in quality/regression checks automatically:

```bash
python3 utils/build_myboard_dict.py \
  --aosp-de /path/to/aosp_de_freq.tsv.gz \
  --aosp-en /path/to/aosp_en_freq.tsv.gz \
  --leipzig-de /path/to/deu_mixed-typical_2011_1M-words.txt \
  --leipzig-en /path/to/eng_news_2023_1M-words.txt \
  --opensub-de /path/to/de_full.txt \
  --opensub-en /path/to/en_full.txt \
  --out-dir app/src/main/assets/myboard/dict \
  --max-de 220000 \
  --max-en 120000
```

## 5. Building & Previewing This Documentation Site

This documentation lives in `website/` using **Astro + Starlight** and compiles to pure static HTML with built-in offline Pagefind search:

```bash
cd website
npm install

# Local live-reload dev server
npm run dev

# Build static HTML into website/dist/ (ready for any static web host)
npm run build

# Preview the built static site locally
npm run preview
```

To deploy to **GitHub Pages**, **Cloudflare Pages**, **Netlify**, or a static web server (Nginx / Caddy), point the build root to `website/`, run `npm run build`, and serve `website/dist/`.

## Upstream Sync Checklist

Before merging or rebasing `upstream/main` (`florisboard/florisboard`), consult `UPSTREAM_PATCHES.md`:

1. Audit all temporary hooks with `rg -n "MYBOARD-TEMP:" app/ lib/`.
2. Retire any `W1`–`W10` workaround whose removal condition has been implemented upstream.
3. Verify `<uses-permission android:name="android.permission.INTERNET" tools:node="remove"/>` remains intact in `app/src/main/AndroidManifest.xml`.
4. Re-run `:app:testDebugUnitTest` and `:app:assembleDebug`.
