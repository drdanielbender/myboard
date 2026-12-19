---
title: NLP & Correction Internals
description: Deep technical reference for the MBT1 CompactWordTrie, German compound splitter, spatial touch decoding, Stage 2 llama.cpp KV-cache, and Bayesian real-word override.
---

Myboard's prediction and correction pipeline (`MyboardTransformerSuggestionProvider`) executes in two stages: a deterministic in-process **Stage 1** (<2 ms) and a debounced asynchronous **Stage 2** in `:ml` (bounded by a 115 ms native soft deadline).

## 1. Offline Dictionary Pipeline (`utils/build_myboard_dict.py`)

The bundled German + English dictionary (`app/src/main/assets/myboard/dict/`) is compiled offline from three open corpora:

1. **Leipzig Corpora Collection** (`deu_mixed-typical_2011_1M`, `eng_news_2023_1M`, CC-BY 4.0) — authoritative German true-casing (noun capitalization) and broad prose/news vocabulary.
2. **HermitDave FrequencyWords / OpenSubtitles 2018** (MIT / CC-BY-SA 4.0) — conversational frequency calibration (`0.55 × p_sub + 0.45 × p_leip`, log-mapped onto the AOSP `0..255` scale) so spoken staples (`Danke`, `Hallo`, `übrigens`, `üblich`, `geklappt`, `Plätzchen`, `Badehose`) rank accurately above formal/encyclopedic entries.
3. **AOSP LatinIME Wordlists** (Apache-2.0) — curated baseline words, English contractions (`don't`, `it's`, `can't`), and `possibly_offensive` flags.

Automated build-time filters remove raw-corpus noise:
- **ASCII-digraph / umlaut-omitted duplicate pruning**: drops non-AOSP ASCII fallbacks (e.g. `fuer`, `ueber`, `strasse`, `ubrigens`) whenever a proper umlaut/ß word is ≥ 8× more frequent.
- **1-edit rare-typo pruning**: removes non-AOSP words sitting 1 edit from a word ≥ 150× more frequent (excluding standard inflection suffixes), catching corpus typos like `vieleicht`.
- **Cross-language contamination guard**: prevents high-frequency English subtitle stopwords (`the`, `and`, `you`) from leaking into German frequencies.

The compiled output contains **166,141 DE + 98,715 EN (253,175 merged entries)**, including 119 lowercase `ä`-initial, 68 `ö`-initial, and 680 `ü`-initial German entries.

---

## 2. MBT1 Compact Flat-Array Trie (`CompactWordTrie`)

To hold 253k+ entries in **~12.2 MB JVM heap** (less than the previous 150k HashMap layout) and load in **~35–50 ms** on Android, `utils/build_myboard_dict.py` compiles the merged entries into a precompiled binary trie (`bilingual_dict.bin.gz`, **2.4 MB** gzipped):

- **Alphabet & keying**: Every key is normalized via `GermanFolding.stripUmlauts()` to a 28-symbol ASCII alphabet (`a-z`, `'`, `-`).
- **BFS contiguous-children layout**:
  - Nodes (`716,368` total) are emitted in BFS order so `nodeFirstChild` is reconstructed linearly from 1-byte `childCount` on load (not stored in the file).
  - Canonical entries are ordered in BFS terminal-node order so `nodeEntryStart` is reconstructed linearly from 1-byte `entryCount`.
  - Canonical UTF-8 strings live in one contiguous `ByteArray` pool (`2.47 MB`) indexed by 1-byte lengths reconstructed into `wordOffsets: IntArray`—eliminating ~250k per-word JVM `String` objects.
  - Each node packs `charCode (6b) | childCount (6b) | entryCount (8b) | maxSubtreeFreq (8b)` into a single 32-bit `Int`.
- **Zero-RAM German digraph folding**: Instead of storing a separate `digraphMap`, `BilingualDictionaryEngine` collapses typed `ae/oe/ue/ss` pairs into `a/o/u/s` variants on demand and verifies candidates against `GermanFolding.foldToAsciiDigraph()`.

### Full-Vocabulary Best-First Fuzzy Search (`searchFuzzy`)
- Uses a zero-boxing primitive min-heap (`FuzzyMinHeap`) and open-addressing state table (`LongIntTable`) to explore substitutions, adjacent transpositions (`0.50`), deletions (`0.65`), and insertions (`0.65`, or `0.25` for `'`) across the **entire 253k vocabulary** in umlaut-stripped space.
- Dynamic cost budgets scale with word length (`0.65` for len ≤ 2, `0.78` for len 3, `1.05` for len 4–5, `1.45` for len ≥ 6), handling 2-adjacent-key slips anywhere in a word—including the first two letters (`frklappt` → `geklappt`, cost `0.90`).
- A small per-character progress tie-breaker drives matching tails straight to leaves, while dynamic cutoff tightening keeps common exact/1-edit lookups under ~0.2 ms and hard 2-edit queries around ~1–2 ms.
- Prefix completions (`collectTopPrefixes`) walk to the umlaut-stripped prefix node and pop children from a max-heap ordered by `maxSubtreeFreq` in O(k log k).

---

## 3. German Compound Splitter (`GermanCompoundSplitter`)

For unknown words of length `7..30` when `languageBias != EN` and full-word search yields no strong hit (`editCost > 0.40`):

1. **Clean 2-part splits**: Checks all splits with German *Fugenlaute* (`""`, `"s"`, `"es"`, `"n"`, `"en"`, `"e"`, `"er"`) where both halves match strong German dictionary entries (`deFreq >= 72`), restoring umlauts and noun capitalization (`Streitgesprach` → `Streitgespräch`).
2. **1-part fuzzy reconstruction**: If no clean split matches, anchors one strong exact constituent (`deFreq >= 85`, len ≥ 4) and runs a tight fuzzy trie search (`budget <= 0.72`) on the other half (`Tgerapieplatz` → `Therapie` + `Platz` → `Therapieplatz`; `Urlaunsantrag` → `Urlaubsantrag`).

---

## 4. Spatial Touch-Coordinate Decoding (`SpatialTouchTrace`)

When typing on the touch keyboard:
- `TouchGeometryExtractor` caches normalized `[0..1]` key centers and median `(keyWidth, keyHeight)` from the active `TouchKeyboard` layer.
- `PointerTracker` records each letter tap's normalized `down.position` into `TouchTraceBuffer` (RAM-only) immediately before `emit()` triggers `suggest()`.
- `TouchTraceBuffer.snapshotForWord()` verifies a strict 1-for-1 character match against `parsed.currentWord`; pastes, voice commits, or cursor jumps automatically return `null` and fall back to discrete `KeyProximity`.
- Key-width-normalized distance `d = sqrt(((p_x - k_x) / w)² + ((p_y - k_y) / h)²)` maps smoothly onto substitution cost:
  - `d ≤ 0.55` → `0.15` (borderline edge tap)
  - `d = 1.00` → `0.45` (matches discrete `KeyProximity`)
  - `d = 1.55` → `0.78`, `d ≥ 2.10` → `1.00`
- Plugs directly into `CompactWordTrie.searchFuzzy()`'s `subCostsMilli` table and `KeyProximity.weightedDamerauLevenshtein()`.

---

## 5. Personal Lexicon Overlay (`PersonalLexiconOverlay` & `PersonalLexiconStore`)

- Stored in an isolated local SQLite DB (`myboard_personal_lexicon.db`, capped at 5,000 confirmed + 2,000 pending entries) without touching upstream Room schemas.
- Attached as a thread-safe in-memory overlay on `BilingualDictionaryEngine`:
  - Confirmed personal words (and read-only FlorisBoard/Android User Dictionary entries) participate in exact, umlaut, prefix, and fuzzy lookups.
  - Blocked words are filtered from both Stage 1 and Stage 2 (`isWordAllowed`).
  - Frequently accepted base-dictionary words receive a bounded `+0..+25` frequency boost.

---

## 6. Stage 2 On-Device Transformer (`llama.cpp`) & Score Fusion

Inside `:ml` (`lib/myboard-llm/src/main/cpp/myboard_llm_jni.cpp`):

- **Incremental KV-cache reuse**: Tokenizes preceding context (trimming trailing space so SentencePiece/BPE predicts word-initial space tokens), computes the longest common token prefix (`lcp`) with `cached_tokens`, rolls back only the diverged suffix via `llama_memory_seq_rm`, and decodes only new tokens.
- **Zero-forward-pass 1-token scoring**: Single-token candidates read directly from `cached_logits`. Multi-token words (such as German compounds) are evaluated in one batch, rolled back immediately, and length-normalized by `K^0.70`.
- **Top-1024 prefix & 1-edit fuzzy logit rescue**: `nativePredictPrefixWords` runs `std::nth_element` + `std::sort` on the top 1,024 cached logits using UTF-8 umlaut-stripped prefix matching, plus a zero-extra-forward-pass 1-edit fuzzy fallback when exact prefix matches are sparse (length ≥ 4).
- **Mid-word score fusion (`CandidateScoreFusion`)**:
  - Softmax over valid LM log-probabilities at temperature `T = 1.5`:
    ```text
    combinedScore(i) = 0.45 * dictScore(i) + 0.55 * p_LM(i)
    ```
  - **Bayesian noisy-channel real-word error override**: A valid dictionary word `w_typed` (length ≥ 3, ≥ 1 preceding word in the current sentence) is overridden by a close physical neighbor `w*` (`editCost ≤ 0.55`, non-prefix) if and only if:
    1. Typed word is contextually implausible: `logP_LM(w_typed | C) ≤ -5.8` (`≤ -7.0` for 1-word context).
    2. Replacement is plausible: `logP_LM(w* | C) ≥ -12.0`.
    3. Strong net noisy-channel gain (`λ = 2.5`):
       ```text
       [logP_LM(w* | C) - logP_LM(w_typed | C)] - 2.5 * editCost(w_typed, w*) >= 2.2 nats (2.4 for 1-word context)
       ```
    4. Runner-up margin `≥ 1.2` nats.
    5. Final candidate clears `AutoCommitRevertTracker`'s strict `confidence ≥ 0.78` and `margin ≥ 0.10` gates.
