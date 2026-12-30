---
title: Word Predictions & Autocorrect
description: How Myboard predicts words, fixes typos and German compounds, and uses an optional on-device GGUF transformer.
---

Myboard combines an instant in-process bilingual dictionary (**Stage 1**, <2 ms) with an optional, process-isolated on-device causal transformer (**Stage 2**, `llama.cpp`). Both stages run strictly offline.

## Simultaneous German + English Typing

You do not need to switch languages or keyboard layouts when alternating between German and English:

- A rolling 20-word detector (`SentenceLanguageDetector`) observes what you have typed—across sentence boundaries—and sets a live bias (`DE`, `EN`, or neutral `BOTH`).
- Typing `haus` capitalizes to `Haus`, while typing `gift` in an English sentence stays lowercase `gift` instead of being clobbered into German `Gift`.
- In an empty text field, Myboard starts in balanced bilingual mode (`BOTH`).

## What Stage 1 Corrects Instantly (<2 ms)

Backed by a precompiled **253,175-entry** German + English compact trie (`bilingual_dict.bin.gz`), Stage 1 handles:

| Correction Type | Examples |
| :--- | :--- |
| **Omitted umlauts & diacritics** | `ubrigens` → `übrigens`, `Platzchen` → `Plätzchen`, `fur` → `für`, `mussen` → `müssen` |
| **German ASCII digraphs** | `fuer` → `für`, `ueber` → `über`, `strasse` → `Straße`, `strassw` → `Straße` |
| **German noun capitalization** | `haus` → `Haus`, `gespräch` → `Gespräch` (respecting English lowercase words) |
| **1-edit & 2-edit keyboard slips** | `Dankr` → `Danke`, `geszrahlt` → `gestrahlt`, `ublivh` → `üblich`, `frklappt` → `geklappt` |
| **Missed spaces** | `thebuilding` → `the building`, `thebbuilding` → `the building`, `keinevAhnung` → `keine Ahnung` |
| **Missing trailing letters** | `Badehos` → `Badehose`, `Wochenend` → `Wochenende` |
| **Spatial touch-coordinate disambiguation** | Tapping the left edge of `r` strongly favors `e` (`Danke`) over `t` (`Dankt`), using the exact rendered key geometry in RAM |
| **Unseen German compounds** | `Streitgesprach` → `Streitgespräch`, `Tgerapieplatz` → `Therapieplatz`, `Urlaunsantrag` → `Urlaubsantrag` |
| **Umlaut-tolerant prefix completions** | `ubrig` → `übrigens`, `Platzch` → `Plätzchen`, `wahrsc` → `wahrscheinlich` |

Missed-space suggestions work with the bundled dictionary. Myboard looks for a single clear split into two common words in German or English when a space was omitted or a nearby bottom-row key was pressed. It keeps the typed casing and checks for valid words and plausible German compounds before offering the split. When auto-accept is enabled and the correction is highlighted, Space accepts it and one immediate Backspace restores the original text.

## Auto-Commit Modes & Zero-Lock-In Safety Nets

Myboard keeps the Smartbar highlight and Space auto-commit 100% consistent: **only the single highlighted chip** will ever be committed on Space, sentence/clause punctuation (`. , ? ! ; :`), newline, or Enter action.

### Auto-Commit Modes
Configure under **Settings → Word Predictions**:

1. **Off**: Predictions appear in the Smartbar for manual tapping; Space never replaces text.
2. **Auto-accept on Space & punctuation** *(default — High-Confidence Fixes)*:
   - Auto-commits unambiguous typo, umlaut, and capitalization fixes (`confidence >= 0.78`, runner-up margin `>= 0.10`).
   - Never overwrites a valid dictionary word unless Stage 2's strict Bayesian real-word override proves it does not fit the sentence.
3. **Auto-accept most likely word**:
   - Also auto-accepts the top completion when typing a partial non-valid word (`confidence >= 0.35`).
   - Still enforces the same strict gate before touching any valid dictionary word.

### Built-In Escape Hatches
- **Verbatim `keep` chip**: Whenever a suggestion is highlighted for auto-commit, your exact typed text appears right next to it labeled **`keep`** (e.g. `[them] | then (keep) | the`). Tapping `keep` commits your exact word and suppresses re-correction for the rest of the text field—and if **Learn personal words** is enabled, permanently saves unknown words.
- **1-step immediate Backspace revert**: If Space auto-commits a word you did not want (`then` → `them `), pressing **Backspace** once immediately deletes `them `, restores `then`, and suppresses re-correcting it in that field.

---

## Optional On-Device LLM (Stage 2)

Adding a quantized GGUF language model unlocks:

- **Contextual candidate reranking**: Uses up to 384 characters of preceding text to rank candidates by sentence fit.
- **Next-word prediction**: Suggests likely next words immediately after Space (never auto-committed).
- **Contextual real-word error correction**: Catches single-key or umlaut slips that happen to form another valid word—for example:
  - `"now I want then"` → **`"now I want them"`**
  - `"Das Wetter ist sehr schon"` → **`"Das Wetter ist sehr schön"`**
  - `"Ich bin mit sicher"` → **`"Ich bin mir sicher"`**
  - `"Please send the from"` → **`"Please send the form"`**
- **1-edit fuzzy logit rescue**: Recovers contextually obvious out-of-vocabulary or misspelled words directly from the model's cached top-1024 logits with zero extra forward passes.

### Recommended Models (4 GB+ Devices)

Because Myboard has no `INTERNET` permission, you download the `.gguf` file in your browser and import it offline:

| Model | Size | Best For |
| :--- | :--- | :--- |
| **Gemma-3-270M Base QAT Q4_0** *(recommended)* | ~241 MB | Optimal next-word prediction and bilingual DE+EN probability calibration |
| **Gemma-3-270M-IT Q4_K_M** | ~253 MB | Strong general DE+EN reranking and real-word error correction |

### Importing a GGUF Model
1. Open **Settings → Word Predictions**.
2. Tap one of the **Download** links to fetch the `.gguf` file in your browser.
3. Tap **Import .gguf model (offline)** and select the downloaded file via Android's file picker.
4. Myboard copies the file into app-private storage (`filesDir/myboard/`), verifies its GGUF header live (`Open → Copy → Verify → Install`), and offers a one-tap **Load into :ml now** button.

### Tuning for Speed, Battery & E Ink
- **CPU threads** (`1–6`, default `2`): Matches dual performance cores on typical mobile SoCs without thermal throttling.
- **Context tokens (`n_ctx`)** (default `256`): Keeps KV-cache memory under ~10–15 MB.
- **Debounce delay** (`50–250 ms`, default `105 ms`): Waits briefly between keystrokes so fast typing cancels stale inference requests.
- **Idle auto-unload** (`15–300 s`, default `60 s`): Automatically unloads the model after you close the keyboard to keep RAM free.
