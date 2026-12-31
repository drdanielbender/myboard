# How Word Prediction and Correction Work in Myboard

Myboard is a strictly offline, bilingual (**German + English**) Android keyboard built on FlorisBoard (`keyboard3`). Its word prediction and autocorrection engine combines a sub-2 ms in-process bilingual dictionary with an optional, process-isolated on-device transformer (`llama.cpp` running quantized GGUF models such as Gemma-3-270M).

This document explains the end-to-end architecture, scoring formulas, general real-word contextual correction rule, safety nets, E Ink optimizations, and privacy invariants.

---

## 1. Design Goals

- **100% offline by construction**: `android.permission.INTERNET` is explicitly removed at manifest merge time. Every lookup, language-model forward pass, and model import stays on-device.
- **Simultaneous German + English typing**: Users can switch languages between sentences—or even within the same conversation—without manually toggling keyboard layouts or languages.
- **Instant feedback + contextual intelligence**: A deterministic dictionary provides typo fixes in under 2 ms, while a debounced causal transformer refines rankings, injects contextual completions, predicts next words, and catches contextually broken real-word typos.
- **Safe on 4 GB RAM & E Ink devices**: The native LLM runs in an isolated `:ml` Android service process using `mmap`, unloads automatically after idle periods, and suppresses redundant UI updates when the visible top-3 suggestions do not change.
- **Non-intrusive autocorrect**: Every Space auto-commit is previewed via a Smartbar highlight, accompanied by a one-tap verbatim `keep` chip, and reversible with a single immediate Backspace.

---

## 2. Two-Stage Hybrid Architecture

When the text around the cursor changes, Myboard runs a two-stage pipeline coordinated by `MyboardTransformerSuggestionProvider`:

```mermaid
flowchart TD
    A["Editor Text Change (K3Content)"] --> B{"MyboardPrivacyGate<br/>Password / Incognito / No-Learning?"}
    B -- Yes --> C["Clear Suggestions & Flush :ml KV Cache"]
    B -- No --> D["MyboardTextContext.parse()<br/>precedingContext (≤384 chars), currentWord, isPostSpace"]
    D --> E["SentenceLanguageDetector.detect()<br/>DE / EN / BOTH bias"]
    E --> F{"Mid-word or Post-space?"}

    F -- "Mid-word" --> G["Stage 1 (&lt;2 ms, in-process)<br/>BilingualDictionaryEngine.suggest()<br/>Exact, Umlaut/Case, 1-Edit Proximity, Prefix, 2-Edit"]
    G --> H["Immediate Smartbar Update<br/>(Valid typed words never auto-committed here)"]
    G --> I["Debounce (~105 ms)<br/>Cancel stale epochs on new keystrokes"]
    I --> J["Stage 2 (:ml Process via AIDL)<br/>1. predictPrefixWords() from top-512 logits<br/>2. scoreCandidates() using incremental KV cache"]
    J --> K["CandidateScoreFusion.fuseMidWordCandidates()<br/>Dict + Softmax LM + Noisy-Channel Real-Word Override"]
    K --> L{"E Ink Diff Check<br/>Visible top-3 labels or highlight changed?"}
    L -- Yes --> M["AutoCommitRevertTracker.annotateHighlight()<br/>Highlight auto-commit winner + insert 'keep' chip"]
    L -- No --> N["Skip UI Redraw"]

    F -- "Post-space" --> O["Debounce (~105 ms)<br/>:ml predictNextWords()"]
    O --> P["Emit Next-Word Suggestions<br/>(Never eligible for Space auto-commit)"]
```

---

## 3. Stage 1: Fast Bilingual Dictionary & Physical Typo Engine

Stage 1 runs in-process in `BilingualDictionaryEngine`, backed by a precompiled flat-array `CompactWordTrie` (`bilingual_dict.bin.gz`, ~253k merged German + English entries blended from Leipzig Corpora, OpenSubtitles FrequencyWords, and AOSP LatinIME, ~12 MB JVM heap, ~38 ms cold load).

### 3.1 Context Extraction & Sentence Language Bias

1. **`MyboardTextContext`** extracts up to **384 characters** before the cursor (`precedingContext`), the active token being typed (`currentWord`, allowing internal apostrophes such as `don't` or `geht's`), and flags for `isPostSpace` and `isSentenceStart`.
2. **`SentenceLanguageDetector`** inspects up to the last **20 words** of `precedingContext` to infer `LanguageBias` (`DE`, `EN`, or `BOTH`):
   - German orthographic characters (`ä`, `ö`, `ü`, `ß`) contribute a strong `+140` German cue.
   - Words whose dictionary frequency differs by at least `20` between DE and EN accumulate evidence for the stronger language.
   - If one language leads by at least `45` points, that language becomes the active bias; otherwise the detector stays neutral (`BOTH`).
   - Because the window spans sentence boundaries and resets only in an empty field, multi-sentence English or German messages retain their language context.

### 3.2 Candidate Generation

For any alphabetic `currentWord` (numbers, URLs, and emails are skipped), `BilingualDictionaryEngine.suggest()` collects candidates using these mechanisms.

| Mechanism | Examples | Base Edit Cost |
| :--- | :--- | :---: |
| **Exact match** | `the` → `the`, `Haus` → `Haus` | `0.00` |
| **Case folding** | `haus` → `Haus`, `essen` → `Essen` | `0.08` |
| **German ASCII digraph folding** | `fuer` → `für`, `strasse` → `Straße`, `ueber` → `über` | `0.12` |
| **Umlaut / diacritic stripping** | `fur` → `für`, `mussen` → `müssen`, `schon` → `schön` | `0.18` |
| **Apostrophe insertion** | `dont` → `don't`, `its` → `it's` | `0.25` |
| **1-edit adjacent key substitution** (`KeyProximity`, dist ≤ 1.20) | `then` → `them` (`n`↔`m`), `mit` → `mir` (`t`↔`r`) | `0.45` |
| **1-edit adjacent transposition** | `teh` → `the`, `from` → `form` | `0.50` |
| **1-edit insertion / deletion** | `vieleicht` → `vielleicht`, `hauss` → `Haus` | `0.65` |
| **Missed space** (`MissedSpaceCorrector`) | `thebuilding` → `the building`, `thebbuilding` → `the building`, `keinevAhnung` → `keine Ahnung` | `0.18` for an omission, `0.38` for a nearby bottom-row key |
| **1-edit diagonal key substitution** (dist ≤ 1.75) | Diagonal neighbors on QWERTZ/QWERTY | `0.72` |
| **1-edit distant key substitution** (dist > 1.75) | Distant keys | `1.00` |
| **Full-vocab weighted Trie fuzzy search** (`CompactWordTrie.searchFuzzy`) | 1-edit & 2-edit slips anywhere in the word (`frklappt` → `geklappt`, `ublivh` → `üblich`, `Dankr` → `Danke`) in umlaut-stripped space | `≤ 1.45` |
| **Max-freq guided umlaut-tolerant prefix completions** (`CompactWordTrie.collectTopPrefixes`) | `wahrsc` → `wahrscheinlich`, `ubrig` → `übrigens`, `Platzch` → `Plätzchen` | `0.08–0.72` |
| **German compound splitter fallback** (`GermanCompoundSplitter`) | Unseen compounds & 1-part compound typos with *Fugenlaute* (`Streitgesprach` → `Streitgespräch`, `Tgerapieplatz` → `Therapieplatz`) | `≤ 1.37` |

`KeyProximity` uses physical 2D key coordinates for both **QWERTZ** (default German bilingual layout) and **QWERTY** (English layout). When typing on touch keyboards, `TouchTraceBuffer` also records the exact normalized `(x, y)` tap coordinates for the active word in RAM (strictly cleared on Space/cursor move/privacy), letting `CompactWordTrie` and `KeyProximity` assign lower costs to borderline edge taps (e.g., left-edge `r` → `e` costs `~0.18` vs right-edge `r` → `t` `~0.70`). An opt-in `PersonalLexiconOverlay` / `PersonalLexiconStore` layers user-confirmed words (`keep` taps or 2-session repeated commits) and Smartbar-blocked words over the immutable base trie.

### 3.3 Bilingual Case & Validity Protection

- **German noun capitalization without clobbering English**: Typing lowercase `haus` is not valid in EN or DE lowercase, so `Haus` is offered and eligible for auto-commit. Typing lowercase `gift` *is* valid in English (`gift`), so the dictionary stage does not blindly overwrite it with German `Gift`.
- **Protected word threshold**: `isProtectedValidWord()` checks whether the typed word exists in the active `languageBias` with frequency `>= 90` (on the 0–255 scale). Obscure tail fragments below `90` (e.g., rare `vers` vs. `version`) do not block obvious completions, while all normal words remain protected in Stage 1.

### 3.4 Missed-Space Correction

The dictionary checks tokens of up to 26 letters for a single clear split. Both parts must be common exact spellings in the same language and at least two letters long. At each boundary, Myboard checks for an omitted space or one stray key in the middle of the bottom letter row on QWERTZ or QWERTY. The split preserves typed casing. The dictionary skips ambiguous splits and checks for known words and plausible German compounds before offering a correction.

Missed-space suggestions work without an LLM. They use the existing Smartbar ranking and auto-accept mode. When Space commits a highlighted split, one immediate Backspace restores the original unsplit text and suppresses repeat auto-accept for that input in the current field.

---

## 4. Stage 2: On-Device Transformer (`:ml` Process & `llama.cpp`)

When a GGUF model is configured and enabled, Stage 2 runs asynchronously after a configurable debounce (default **105 ms**) in a separate `:ml` process (`MyboardMlService`) over AIDL (`MyboardLlmClient`).

### 4.1 Incremental KV-Cache Reuse

In `myboard_llm_jni.cpp`, the engine maintains the exact token sequence currently resident in KV-cache sequence `0` together with the final-position logits:

1. On each call, the preceding context is tokenized (trimming a trailing space so SentencePiece/BPE predicts word-initial space tokens matching training distribution).
2. The engine computes the longest common token prefix (`lcp`) with `cached_tokens`, rolls back only the diverged suffix via `llama_memory_seq_rm`, and decodes only the new tokens.
3. Because normal typing appends words monotonically, **KV-cache sync evaluates only the newly typed word**, and **every single-token candidate is scored in zero forward passes** by reading directly from `cached_logits`.
4. Multi-token candidates (such as longer German compounds) are evaluated in a single batch and rolled back immediately, with length normalization $\text{score} = \frac{\sum_k \log P(t_k \mid C, t_{<k})}{K^{0.70}}$ so compound words are not unfairly penalized.
5. A **115 ms soft deadline** bounds worst-case native runtime; if an IPC call times out or returns `null`, Myboard silently keeps Stage 1's dictionary suggestions.

### 4.2 Mid-Word Contextual Prefix Injection & Rerank Pool

Before scoring, Myboard enriches the dictionary candidate pool in two ways:

1. **Close-neighbor preservation (`selectRerankSlice`)**: Up to 10 dictionary candidates are selected for `:ml` scoring, explicitly reserving slots for the **exact typed word** and up to **4 close non-prefix physical-typo neighbors** (`editCost <= 0.55`). This ensures that prefix-heavy words (like German `mit`, which has many high-frequency prefixes such as `Mitte`, `Mittel`, `Mittag`, `Mitarbeiter`) do not crowd out critical 1-key-slip neighbors like `mir`.
2. **LLM prefix & fuzzy logit rescue (`nativePredictPrefixWords`)**: The native engine scans the top-1024 next-token logits using umlaut-stripped case-insensitive prefix matching (plus a zero-extra-forward-pass 1-edit fuzzy fallback for words of length ≥ 4 when exact prefix hits are sparse, with up to 2 subword continuation steps). Contextually important words outside the dictionary or with typos (e.g., `"I have been thinking about ha"` → `"having"`, or OOV 1-edit typos) are merged into the pool (up to 14 total candidates).

All merged candidates are then scored together via `nativeScoreCandidates(precedingContext, candidates)`.

### 4.3 Post-Space Next-Word Prediction

When the cursor immediately follows whitespace (`isPostSpace == true`), Stage 1 returns an empty list and Stage 2 calls `nativePredictNextWords` on the cached logits (top-32 initial tokens, filtering non-word pieces and offensive words when blocked, with optional speculative subword completion). Post-space predictions are **never** eligible for Space auto-commit.

---

## 5. Score Fusion & Contextual Real-Word Error Correction

Once `lmLogProbs` return from `:ml`, `CandidateScoreFusion.fuseMidWordCandidates()` combines dictionary and transformer evidence.

### 5.1 Standard Mid-Word Fusion

1. Valid LM log-probabilities (`> -90`) are converted into a normalized distribution using softmax with temperature $T = 1.5$:
   $$p_{\text{LM}}(i) = \frac{\exp\big((\ell_i - \ell_{\max}) / 1.5\big)}{\sum_j \exp\big((\ell_j - \ell_{\max}) / 1.5\big)}$$
2. Each candidate receives a fused ranking score:
   $$\text{combinedScore}_i = 0.45 \cdot \text{dictScore}_i + 0.55 \cdot p_{\text{LM}}(i)$$
3. When the typed word is **not** a protected valid word in the active language, LM probability also boosts candidate confidence:
   - Non-prefix typo fixes: `0.65 * dictConfidence + 0.40 * lmProb` (eligible for high-confidence auto-commit when `>= 0.76`).
   - Prefix completions: `0.55 * dictConfidence + 0.45 * lmProb` (never auto-committed in conservative mode; available in `MOST_LIKELY_WORD` mode).

### 5.2 General Rule for Contextual Real-Word Errors (Bayesian Noisy-Channel Override)

Standard autocorrect engines refuse to replace a word that already exists in the dictionary (`then`, `mit`, `schon`, `from`). However, single-key slips frequently produce another valid word that makes no sense in the sentence:

- `"now I want then"` → **`"now I want them"`** (`n`↔`m` adjacent key)
- `"Das Wetter ist sehr schon"` → **`"Das Wetter ist sehr schön"`** (omitted umlaut)
- `"Ich bin mit sicher"` → **`"Ich bin mir sicher"`** (`t`↔`r` adjacent key)
- `"Please send the from"` → **`"Please send the form"`** (adjacent transposition)

Instead of hardcoding word pairs, Myboard expresses this as a **general Bayesian noisy-channel decision rule**. By Bayes' theorem, the log-posterior that the user intended candidate $w$ given typed word $w_{\text{typed}}$ and preceding context $C$ is proportional to:

$$S(w \mid w_{\text{typed}}, C) = \log P_{\text{LM}}(w \mid C) - \lambda \cdot \text{editCost}(w_{\text{typed}}, w)$$

The net log-odds advantage of correcting $w_{\text{typed}} \to w^*$ over keeping $w_{\text{typed}}$ (whose `editCost` is `0`) is:

$$\text{netGain}(w^*) = S(w^* \mid w_{\text{typed}}, C) - \log P_{\text{LM}}(w_{\text{typed}} \mid C) = \Big[\log P_{\text{LM}}(w^* \mid C) - \log P_{\text{LM}}(w_{\text{typed}} \mid C)\Big] - \lambda \cdot \text{editCost}(w_{\text{typed}}, w^*)$$

A valid dictionary word $w_{\text{typed}}$ is promoted for contextual real-word auto-commit **if and only if every general guardrail below passes**:

| Guardrail | Constant / Threshold | Purpose |
| :--- | :--- | :--- |
| **Transformer scored both words** | `lmLogProbs != null`, both `> -90` | Dictionary-only mode never overrides valid words. |
| **Minimum word length** | `length >= 3` | Protects ambiguous 2-letter pairs (`in`/`on`, `is`/`as`, `zu`/`du`). |
| **Current-sentence context** | `>= 1` word after last `. ! ? \n` | Never overrides at sentence start (e.g. `"I went home. Then"`). Single-word contexts (e.g. `"Would live"` → `"Would love"`) use stricter thresholds below. |
| **Typed word is contextually implausible** | $\log P_{\text{LM}}(w_{\text{typed}} \mid C) \le -5.8$ ($\le -7.0$ for 1-word context) | Protects valid but merely less-common choices (e.g. `"Ich bin mit"`, `"I live"`, `"I gave"` vs `"I have"`). |
| **Tight physical typo only** | `!isExact`, `!isPrefix`, `editCost <= 0.55` | Permits case (`0.08`), umlaut (`0.18`), apostrophe (`0.25`), adjacent key (`0.45`), and transposition (`0.50`); excludes deletions/insertions (`0.65`), diagonal/distant substitutions (`0.72`/`1.00`), and prefixes. |
| **Replacement is plausible** | $\log P_{\text{LM}}(w^* \mid C) \ge -12.0$ | Prevents replacing one unlikely word with nonsense while accommodating high-entropy open-class positions on large-vocabulary models (e.g., 262k-vocab Gemma-3-270M where `"to"` takes most mass after `"want "`). |
| **Strong noisy-channel gain** | $\text{netGain}(w^*) \ge 2.2$ nats ($\ge 2.4$ for 1-word context; $\lambda = 2.5$) | Requires $\Delta\log P \ge 3.33$ nats ($\approx 28\times$; $\approx 34\times$ for 1-word context) for an adjacent-key slip (`0.45`), or $\ge 3.45$ nats ($\approx 32\times$) for a transposition (`0.50`). |
| **Clear lead over runner-up** | $S(w^*) - S(w_2) \ge 1.2$ nats ($\approx 3.3\times$) | Avoids blind guesses when two close neighbors are similarly plausible. |

#### Why `"now I want then"` Chooses `"them"` Instead of `"the"`

After `"now I want "`, a left-to-right causal LM often gives `"the"` (as in `"now I want the book"`) a raw log-probability higher than `"them"`. However:

- `"the"` is a **1-character deletion** from `"then"` (`editCost = 0.65 > 0.55`), so it is excluded from the real-word override pool.
- `"them"` is a **same-length adjacent-key slip** (`n`↔`m`, `editCost = 0.45 <= 0.55`).
- On `gemma-3-270m-it-Q4_K_M`, `"then"` scores `-11.95` while `"them"` scores `-8.01`, giving $\text{netGain} = (-8.01 - 2.5 \times 0.45) - (-11.95) = +2.82 \ge 2.4$ nats (~51× more probable in context). `"them"` wins cleanly as a `MyboardWordSuggestionCandidate` with `isContextualRealWordOverride = true`.

---

## 6. Space Auto-Commit, Safety Nets & E Ink Stability

`AutoCommitRevertTracker` enforces a single source of truth between what the Smartbar highlights and what pressing Space commits.

In ordinary text fields, a typed `.`, `,`, `?`, `!`, `;`, or `:` attaches to the preceding word or its punctuation by removing intervening ASCII spaces, including spaces inserted by completion or auto-commit. This spacing rule is independent of the auto-commit setting. The edit planner requires a collapsed selection and matching live editor context, and skips private and specialized fields as well as clipboard input.

Explicit short- and long-message fields can use punctuation spacing with dictionary suggestions disabled. When a surrounding-text response lacks an absolute cursor, Myboard requests extracted text once and checks the cursor and suffix from that single response. It accepts a non-partial window of up to 2,048 UTF-16 code units and inserts punctuation with its existing spacing if verification fails.

### 6.1 Auto-Commit Modes

| Mode | Non-valid Typed Word | Valid Typed Word |
| :--- | :--- | :--- |
| **`OFF`** | Never auto-commits on Space | Never auto-commits |
| **`HIGH_CONFIDENCE_FIXES`** *(default)* | Auto-commits non-prefix fix if `confidence >= 0.78` and margin over runner-up `>= 0.10` | Auto-commits **only** a transformer-verified `isContextualRealWordOverride` passing the strict `>= 0.78` confidence and `>= 0.10` margin gates |
| **`MOST_LIKELY_WORD`** | Auto-commits top predicted word or prefix completion if `confidence >= 0.35` | Same strict gate as above (never uses the relaxed `0.35` completion floor on valid words) |

### 6.2 Escape Hatches (Zero Lock-In)

1. **Smartbar highlight & verbatim `keep` chip**: Whenever Space would auto-commit a replacement (e.g., **`them`**), `annotateHighlight()` marks only that exact chip as highlighted and places the user's exact typed word right next to it labeled **`keep`** (`[them] | then (keep) | the`). Tapping `keep` commits the verbatim word and suppresses re-overriding it for the remainder of the text-field session.
2. **1-step immediate Backspace revert**: If Space auto-commits `"then"` → `"them "`, pressing Backspace immediately deletes `"them "`, restores `"then"`, and adds `"then"` to the in-memory session suppression set so it will not be auto-corrected again in that field.
3. **Session-only memory**: Suppression state lives strictly in RAM and is cleared on `startInputView` / `finishInputView`.

### 6.3 E Ink Optimizations

- **Debounced ML calls**: Keystrokes cancel pending Stage 2 coroutines via a monotonic `requestEpoch`; inference only runs after typing pauses for `debounceMs` (default `105 ms`, configurable `50–250 ms`).
- **Top-3 visible diff suppression**: `CandidateScoreFusion.hasVisibleTop3Changed()` suppresses Stage 2 UI updates unless at least one of the visible top-3 candidate strings or auto-commit highlight flags actually changed.

Backspace shares one editor snapshot between cursor reconciliation and context refill. A matching probe in an ordinary text field suppresses another pre-edit probe for 60 ms while the cached context is usable. A depleted cache or inconsistent state can trigger an immediate read. URL, email, and editor-completion fields keep their prompt reconciliation checks.

---

## 7. Privacy & Resource Controls

- **No network permission**: `<uses-permission android:name="android.permission.INTERNET" tools:node="remove"/>` is enforced in `app/src/main/AndroidManifest.xml`.
- **Sensitive input gate (`MyboardPrivacyGate`)**: Whenever `isIncognitoMode`, `KeyVariation.PASSWORD`, `PASSWORD` / `VISIBLE_PASSWORD` / `WEB_PASSWORD`, or `flagNoPersonalizedLearning` is active:
  - Suggestions immediately return an empty list.
  - Pending `:ml` jobs are cancelled.
  - `clearKvCache()` flushes the native KV cache and cached logits in `:ml`.
- **Idle unload & RAM safety**: When the keyboard hides (`onFinishInputView`), Myboard arms an idle timer (default `60 s`, configurable `15–300 s`) that unloads the GGUF model from `:ml` to free RAM on 4 GB devices.
- **Recommended models**: Quantized base causal models around **170–260 MB** (e.g., **Gemma-3-270M Base QAT Q4_0**, ~241 MB, or **Gemma-3-270M Q4_K_M**, ~253 MB) with `n_ctx = 256` and `n_threads = 2` (matching dual Cortex-A76 big cores).

---

## 8. Source Map

| Component | File | Responsibility |
| :--- | :--- | :--- |
| Text & edit planner | `app/src/main/kotlin/de/teamknowledge/myboard/nlp/MyboardTextContext.kt` | Cursor parsing, 384-char context window, smart-space replacement plans |
| Language bias detector | `app/src/main/kotlin/de/teamknowledge/myboard/nlp/SentenceLanguageDetector.kt` | Rolling 20-word DE/EN/BOTH sentence language detection |
| Bilingual dictionary | `app/src/main/kotlin/de/teamknowledge/myboard/nlp/BilingualDictionaryEngine.kt` | Simultaneous DE+EN lookup, umlaut/digraph folding, length-normalized confidence, compound fallback |
| Compact word trie | `app/src/main/kotlin/de/teamknowledge/myboard/nlp/CompactWordTrie.kt` | Precompiled MBT1 flat-array trie, max-freq prefix search, keyboard-weighted A* fuzzy search |
| Missed-space correction | `app/src/main/kotlin/de/teamknowledge/myboard/nlp/MissedSpaceCorrector.kt` | Bounded exact dictionary splits for omitted spaces and stray bottom-row keys |
| German compound splitter | `app/src/main/kotlin/de/teamknowledge/myboard/nlp/GermanCompoundSplitter.kt` | Productive German compound decompounding with *Fugenlaute* and 1-part typo reconstruction |
| Personal learned lexicon | `app/src/main/kotlin/de/teamknowledge/myboard/nlp/PersonalLexicon.kt` / `PersonalLexiconStore.kt` | Opt-in local SQLite store + in-memory overlay for learned/blocked words & user-dict merge |
| Spatial touch decoding | `app/src/main/kotlin/de/teamknowledge/myboard/nlp/SpatialTouchTrace.kt` / `ime/TouchGeometryExtractor.kt` | RAM-only per-word normalized tap coordinates & rendered key-center spatial cost model |
| Offline dict builder | `utils/build_myboard_dict.py` | Reproducible Leipzig + OpenSubtitles + AOSP dictionary blender & MBT1 binary trie compiler |
| Keyboard proximity | `app/src/main/kotlin/de/teamknowledge/myboard/nlp/KeyProximity.kt` | QWERTZ/QWERTY key coordinates & weighted Damerau-Levenshtein costs |
| German orthography | `app/src/main/kotlin/de/teamknowledge/myboard/nlp/GermanFolding.kt` | Digraph folding, diacritic stripping, case-style preservation |
| Hybrid provider & fusion | `app/src/main/kotlin/de/teamknowledge/myboard/nlp/MyboardTransformerSuggestionProvider.kt` | Two-stage orchestration, `CandidateScoreFusion`, Bayesian real-word override, E Ink diff |
| Auto-commit & revert | `app/src/main/kotlin/de/teamknowledge/myboard/nlp/AutoCommitRevertTracker.kt` | Space auto-commit gating, highlight + `keep` chip, 1-step Backspace revert |
| Privacy gate | `app/src/main/kotlin/de/teamknowledge/myboard/nlp/MyboardPrivacyGate.kt` | Password/incognito suppression and KV-cache clearing |
| Native LLM engine | `lib/myboard-llm/src/main/cpp/myboard_llm_jni.cpp` | `llama.cpp` JNI bindings, incremental KV cache, prefix/next-word/candidate scoring |
| Isolated `:ml` service | `lib/myboard-llm/src/main/kotlin/de/teamknowledge/myboard/llm/MyboardMlService.kt` | Process-isolated model lifecycle, AIDL RPC, idle auto-unload |
