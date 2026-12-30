/*
 * Copyright (C) 2026 Myboard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package de.teamknowledge.myboard.nlp

import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Fast, strictly offline, simultaneous German + English dictionary and typo corrector.
 *
 * Backed by [CompactWordTrie] (250k+ bilingual entries in ~12 MB JVM heap, <2 ms lookups):
 * - Exact case-sensitive & case-folded lookup across DE and EN simultaneously
 * - Umlaut-normalized search space (`fur` -> `für`, `ubrigens` -> `übrigens`, `ublivh` -> `üblich`)
 * - German ASCII digraph folding (`fuer` -> `für`, `strasse` -> `Straße`, `ueber` -> `über`)
 * - German noun capitalization (`haus` -> `Haus`) without clobbering valid lowercase DE/EN words (`gift`, `essen`)
 * - Full-vocabulary keyboard-proximity weighted best-first fuzzy search (handles 1-edit and 2-edit
 *   slips anywhere in the word, including first-two-letter slips like `frklappt` -> `geklappt`)
 * - Max-subtree-frequency guided umlaut-tolerant prefix completions (`ubrig` -> `übrigens`)
 * - German compound-word splitting & reconstruction fallback (`Streitgesprach` -> `Streitgespräch`,
 *   `Tgerapieplatz` -> `Therapieplatz`)
 */
class BilingualDictionaryEngine private constructor(
    private val trie: CompactWordTrie,
) {
    /** Optional thread-safe personal learned/blocked word & user-dictionary overlay. */
    @Volatile
    var personalOverlay: PersonalLexiconOverlay? = null
    data class Entry(
        val canonical: String,
        val deFreq: Int,
        val enFreq: Int,
        val isOffensive: Boolean,
    ) {
        val maxFreq: Int get() = max(deFreq, enFreq)
    }

    data class DictCandidate(
        val word: String,
        val score: Double,
        val confidence: Double,
        val editCost: Double,
        val isExact: Boolean,
        val isPrefix: Boolean,
        val isAutoCommitCandidate: Boolean,
        val deFreq: Int,
        val enFreq: Int,
    )

    val size: Int get() = trie.size

    /**
     * Returns true if [word] is an exact valid word in the immutable base DE/EN dictionary
     * (excluding the personal overlay).
     */
    fun isValidInBaseDict(word: String, allowPossiblyOffensive: Boolean = false): Boolean {
        return lookupExactOrTitleCaseEntryIndex(word, allowPossiblyOffensive) >= 0
    }

    /**
     * Returns true if [word] is an exact valid word in either German or English (including confirmed
     * personal/user-dictionary words, excluding explicitly blocked words).
     */
    fun isValidWord(word: String, allowPossiblyOffensive: Boolean = false): Boolean {
        val overlay = personalOverlay
        if (overlay != null) {
            if (overlay.isBlocked(word)) return false
            if (overlay.isConfirmedPersonalWord(word)) return true
        }
        return lookupExactOrTitleCaseEntryIndex(word, allowPossiblyOffensive) >= 0
    }

    /**
     * Returns `(deFreq, enFreq)` for [word] (exact match, or lowercase match for TitleCase/ALLCAPS).
     */
    fun getLanguageFrequencies(word: String): Pair<Int, Int> {
        if (word.isEmpty()) return 0 to 0
        val stripped = GermanFolding.stripUmlauts(word)
        val node = trie.findNode(stripped)
        if (node < 0) return 0 to 0

        var exactIdx = -1
        var lowerIdx = -1
        val lower = word.lowercase(Locale.ROOT)
        var bestDe = 0
        var bestEn = 0

        trie.forEachEntryAtNode(node) { idx ->
            val canonical = trie.wordAt(idx)
            if (canonical == word) {
                exactIdx = idx
            } else if (canonical == lower) {
                lowerIdx = idx
            }
            if (canonical.equals(word, ignoreCase = true)) {
                val df = trie.deFreqAt(idx)
                val ef = trie.enFreqAt(idx)
                if (df > bestDe) bestDe = df
                if (ef > bestEn) bestEn = ef
            }
        }
        if (exactIdx >= 0) return trie.deFreqAt(exactIdx) to trie.enFreqAt(exactIdx)
        if (lowerIdx >= 0) return trie.deFreqAt(lowerIdx) to trie.enFreqAt(lowerIdx)
        return bestDe to bestEn
    }

    /**
     * Returns true if [word] is a *protected* common valid word in the active [languageBias]
     * (i.e. auto-commit should NOT overwrite it).
     */
    fun isProtectedValidWord(
        word: String,
        languageBias: LanguageBias = LanguageBias.BOTH,
        allowPossiblyOffensive: Boolean = false,
    ): Boolean {
        val overlay = personalOverlay
        if (overlay != null) {
            if (overlay.isBlocked(word)) return false
            if (overlay.isConfirmedPersonalWord(word)) return true
        }
        val idx = lookupExactOrTitleCaseEntryIndex(word, allowPossiblyOffensive)
        if (idx < 0) return false
        val effFreq = effectiveFreqForLanguage(trie.deFreqAt(idx), trie.enFreqAt(idx), languageBias)
        return effFreq >= PROTECTED_WORD_MIN_FREQ
    }

    private fun lookupExactOrTitleCaseEntryIndex(
        word: String,
        allowPossiblyOffensive: Boolean,
    ): Int {
        if (word.isEmpty()) return -1
        val stripped = GermanFolding.stripUmlauts(word)
        val node = trie.findNode(stripped)
        if (node < 0) return -1

        val isTitleOrUpper = word[0].isUpperCase() && (
            word.length == 1 ||
                word.substring(1).all { !it.isLetter() || it.isLowerCase() } ||
                word.all { !it.isLetter() || it.isUpperCase() }
            )
        val lower = if (isTitleOrUpper) word.lowercase(Locale.ROOT) else null

        var exactIdx = -1
        var lowerIdx = -1
        trie.forEachEntryAtNode(node) { idx ->
            if (!allowPossiblyOffensive && trie.isOffensiveAt(idx)) return@forEachEntryAtNode
            val canonical = trie.wordAt(idx)
            if (canonical == word) {
                exactIdx = idx
            } else if (lower != null && canonical == lower) {
                lowerIdx = idx
            }
        }
        return if (exactIdx >= 0) exactIdx else lowerIdx
    }

    private fun effectiveFreqForLanguage(deFreq: Int, enFreq: Int, languageBias: LanguageBias): Int = when (languageBias) {
        LanguageBias.DE -> deFreq
        LanguageBias.EN -> enFreq
        LanguageBias.BOTH -> max(deFreq, enFreq)
    }

    /**
     * Normalized frequency in `[0.0, 1.0]` for [word] across DE and EN, or `0.0` if absent.
     */
    fun getFrequency(word: String): Double {
        if (word.isEmpty()) return 0.0
        val stripped = GermanFolding.stripUmlauts(word)
        val node = trie.findNode(stripped)
        if (node < 0) return 0.0

        var exactFreq = -1
        var bestCaseInsensitive = 0
        trie.forEachEntryAtNode(node) { idx ->
            val canonical = trie.wordAt(idx)
            val mf = trie.maxFreqAt(idx)
            if (canonical == word) {
                exactFreq = mf
            } else if (canonical.equals(word, ignoreCase = true) && mf > bestCaseInsensitive) {
                bestCaseInsensitive = mf
            }
        }
        val chosen = if (exactFreq >= 0) exactFreq else bestCaseInsensitive
        return chosen / 255.0
    }

    /**
     * Returns all canonical words in the dictionary (for FlorisBoard `SuggestionProvider` interop).
     */
    fun allWords(): List<String> = trie.allWords()

    /**
     * Generates ranked bilingual DE+EN candidates for a currently typed [typedWord].
     */
    fun suggest(
        typedWord: String,
        maxCandidates: Int = 8,
        allowPossiblyOffensive: Boolean = false,
        layout: KeyProximity.Layout = KeyProximity.Layout.QWERTZ,
        sentenceStart: Boolean = false,
        languageBias: LanguageBias = LanguageBias.BOTH,
        touchTrace: WordTouchTrace? = null,
    ): List<DictCandidate> {
        if (typedWord.isEmpty() || maxCandidates <= 0) return emptyList()
        // Do not spell-correct numbers, URLs, emails, or pure punctuation
        if (!typedWord.any { it.isLetter() } || typedWord.any { it.isDigit() || it == '@' || it == '/' }) {
            return emptyList()
        }

        val lower = typedWord.lowercase(Locale.ROOT)
        val stripped = GermanFolding.stripUmlauts(lower)
        val isTypedProtected = isProtectedValidWord(typedWord, languageBias, allowPossiblyOffensive)
        val overlay = personalOverlay
        val bestByDisplay = HashMap<String, DictCandidate>(32)

        fun considerRaw(
            canonical: String,
            deFreq: Int,
            enFreq: Int,
            isOffensive: Boolean,
            editCost: Double,
            isPrefix: Boolean,
            applyPersonalBoost: Boolean = true,
            preserveTypedCasing: Boolean = false,
        ) {
            if (!allowPossiblyOffensive && isOffensive) return
            if (overlay != null && overlay.isBlocked(canonical)) return
            val boost = if (applyPersonalBoost && overlay != null) overlay.baseDictBoostFor(canonical) else 0
            val boostedDeFreq = if (deFreq > 0) min(255, deFreq + boost) else 0
            val boostedEnFreq = if (enFreq > 0) min(255, enFreq + boost) else 0
            val display = if (preserveTypedCasing) {
                canonical
            } else {
                GermanFolding.applyCaseStyle(typedWord, canonical, sentenceStart)
            }
            val isExact = display == typedWord
            val effFreq = effectiveFreqForLanguage(boostedDeFreq, boostedEnFreq, languageBias)
            val baseFreq = if (effFreq > 0) effFreq else max(boostedDeFreq, boostedEnFreq)
            val freqNorm = (baseFreq / 255.0).coerceIn(0.0, 1.0)
            val score = computeScore(
                freqNorm = freqNorm,
                editCost = editCost,
                isExact = isExact,
                isPrefix = isPrefix,
                deFreq = boostedDeFreq,
                enFreq = boostedEnFreq,
                languageBias = languageBias,
            )
            val confidence = computeConfidence(
                typedWord = typedWord,
                display = display,
                freqNorm = freqNorm,
                editCost = editCost,
                isExact = isExact,
                isPrefix = isPrefix,
                isTypedValid = isTypedProtected,
            )
            val eligibleAutoCommit = !isTypedProtected &&
                !isExact &&
                !isPrefix &&
                typedWord.length >= 2 &&
                confidence >= AUTO_COMMIT_CANDIDATE_FLOOR

            val candidate = DictCandidate(
                word = display,
                score = score,
                confidence = confidence,
                editCost = editCost,
                isExact = isExact,
                isPrefix = isPrefix,
                isAutoCommitCandidate = eligibleAutoCommit,
                deFreq = boostedDeFreq,
                enFreq = boostedEnFreq,
            )
            val existing = bestByDisplay[display]
            if (existing == null) {
                bestByDisplay[display] = candidate
            } else {
                // Do not let a 1-char prefix completion downgrade a legitimate 1-missing-letter
                // typo fix (e.g. `Badehos` -> `Badehose`) out of non-prefix auto-commit eligibility.
                val preserveNonPrefixSingleCharFix =
                    !existing.isPrefix &&
                        isPrefix &&
                        !isTypedProtected &&
                        typedWord.length >= 5 &&
                        display.length == typedWord.length + 1
                if (preserveNonPrefixSingleCharFix) {
                    if (candidate.score > existing.score) {
                        bestByDisplay[display] = existing.copy(score = candidate.score)
                    }
                } else if (candidate.score > existing.score) {
                    bestByDisplay[display] = candidate
                }
            }
        }

        fun considerEntryIdx(entryIdx: Int, editCost: Double, isPrefix: Boolean) {
            considerRaw(
                canonical = trie.wordAt(entryIdx),
                deFreq = trie.deFreqAt(entryIdx),
                enFreq = trie.enFreqAt(entryIdx),
                isOffensive = trie.isOffensiveAt(entryIdx),
                editCost = editCost,
                isPrefix = isPrefix,
            )
        }

        // 1. Exact, case-folded, & umlaut-omitted lookup in O(L) via umlaut-stripped trie node
        val exactNode = trie.findNode(stripped)
        if (exactNode >= 0) {
            trie.forEachEntryAtNode(exactNode) { idx ->
                val canonical = trie.wordAt(idx)
                val cost = when {
                    canonical == typedWord -> 0.0
                    GermanFolding.applyCaseStyle(typedWord, canonical, sentenceStart) == typedWord -> 0.0
                    canonical.equals(typedWord, ignoreCase = true) -> CASE_FOLD_COST
                    else -> UMLAUT_STRIP_COST
                }
                considerEntryIdx(idx, editCost = cost, isPrefix = false)
            }
        }
        // Personal learned & user-dictionary exact / case / umlaut lookup
        if (overlay != null) {
            for (pe in overlay.lookupByStripped(stripped)) {
                val cost = when {
                    pe.word == typedWord -> 0.0
                    GermanFolding.applyCaseStyle(typedWord, pe.word, sentenceStart) == typedWord -> 0.0
                    pe.word.equals(typedWord, ignoreCase = true) -> CASE_FOLD_COST
                    else -> UMLAUT_STRIP_COST
                }
                val pf = pe.effectiveOverlayFreq()
                considerRaw(
                    canonical = pe.word,
                    deFreq = pf,
                    enFreq = pf,
                    isOffensive = false,
                    editCost = cost,
                    isPrefix = false,
                    applyPersonalBoost = false,
                )
            }
        }

        // 2. German ASCII digraph folding (`fuer` -> `für`, `strasse` -> `Straße`, `ueber` -> `über`)
        val digraphVariants = expandGermanDigraphCollapses(stripped)
        for (variant in digraphVariants) {
            val node = trie.findNode(variant)
            if (node >= 0) {
                trie.forEachEntryAtNode(node) { idx ->
                    val canonical = trie.wordAt(idx)
                    if (!canonical.equals(typedWord, ignoreCase = true) &&
                        GermanFolding.foldToAsciiDigraph(canonical) == lower
                    ) {
                        considerEntryIdx(idx, editCost = DIGRAPH_FOLD_COST, isPrefix = false)
                    }
                }
            }
        }

        // 3. Full-vocabulary keyboard-proximity weighted best-first fuzzy search in umlaut-stripped space
        if (stripped.length in 2..MAX_EDIT_WORD_LEN) {
            val budget = fuzzyBudgetForLength(stripped.length)
            val activeTrace = if (touchTrace != null && touchTrace.length == stripped.length) touchTrace else null
            trie.searchFuzzy(
                strippedQuery = stripped,
                layout = layout,
                maxBudget = budget,
                maxExpansions = CompactWordTrie.DEFAULT_MAX_EXPANSIONS,
                touchTrace = activeTrace,
            ) { nodeIdx, approxStrippedCost ->
                trie.forEachEntryAtNode(nodeIdx) { idx ->
                    if (!allowPossiblyOffensive && trie.isOffensiveAt(idx)) return@forEachEntryAtNode
                    val canonical = trie.wordAt(idx)
                    val canonicalLower = canonical.lowercase(Locale.ROOT)
                    val exactCost = if (canonicalLower == lower) {
                        if (canonical == typedWord ||
                            GermanFolding.applyCaseStyle(typedWord, canonical, sentenceStart) == typedWord
                        ) {
                            0.0
                        } else {
                            CASE_FOLD_COST
                        }
                    } else if (GermanFolding.foldToAsciiDigraph(canonicalLower) == lower) {
                        DIGRAPH_FOLD_COST
                    } else if (approxStrippedCost == 0.0) {
                        UMLAUT_STRIP_COST
                    } else {
                        val d = KeyProximity.weightedDamerauLevenshtein(
                            a = lower,
                            b = canonicalLower,
                            layout = layout,
                            maxCost = budget + 0.35,
                            touchTrace = activeTrace,
                        )
                        if (d.isInfinite()) return@forEachEntryAtNode
                        d
                    }
                    considerEntryIdx(idx, editCost = exactCost, isPrefix = false)
                }
            }

            // Personal learned & user-dictionary fuzzy typo search (`Mybaord` -> `Myboard`)
            if (overlay != null) {
                for ((pe, cost) in overlay.searchFuzzy(lower, stripped, layout, budget, touchTrace = activeTrace)) {
                    val pf = pe.effectiveOverlayFreq()
                    considerRaw(
                        canonical = pe.word,
                        deFreq = pf,
                        enFreq = pf,
                        isOffensive = false,
                        editCost = cost,
                        isPrefix = false,
                        applyPersonalBoost = false,
                    )
                }
            }

            // Also run a tight fuzzy pass on collapsed digraphs when no strong hit exists yet
            // (handles combined ASCII digraph + 1-key typo, e.g. `strassw` -> `Straße`, `fuerr` -> `für`)
            if (digraphVariants.isNotEmpty()) {
                val bestSoFar = bestByDisplay.values
                    .filter { !it.isPrefix }
                    .minOfOrNull { it.editCost } ?: Double.POSITIVE_INFINITY
                if (bestSoFar > 0.55) {
                    for (variant in digraphVariants) {
                        if (variant.length < 2) continue
                        trie.searchFuzzy(
                            strippedQuery = variant,
                            layout = layout,
                            maxBudget = 0.72,
                            maxExpansions = 600,
                        ) { nodeIdx, _ ->
                            trie.forEachEntryAtNode(nodeIdx) { idx ->
                                if (!allowPossiblyOffensive && trie.isOffensiveAt(idx)) return@forEachEntryAtNode
                                val canonical = trie.wordAt(idx)
                                val folded = GermanFolding.foldToAsciiDigraph(canonical)
                                if (folded == canonical.lowercase(Locale.ROOT)) return@forEachEntryAtNode
                                val d = KeyProximity.weightedDamerauLevenshtein(
                                    a = lower,
                                    b = folded,
                                    layout = layout,
                                    maxCost = 0.72,
                                )
                                if (!d.isInfinite()) {
                                    considerEntryIdx(idx, editCost = d + DIGRAPH_FOLD_COST, isPrefix = false)
                                }
                            }
                        }
                    }
                }
            }
        }

        // 4. Max-subtree-frequency guided prefix completions (umlaut-tolerant: `ubrig` -> `übrigens`)
        if (stripped.length >= 2) {
            trie.collectTopPrefixes(
                strippedPrefix = stripped,
                maxResults = MAX_PREFIX_RESULTS,
                allowPossiblyOffensive = allowPossiblyOffensive,
            ) { idx ->
                val canonical = trie.wordAt(idx)
                val extraChars = (canonical.length - typedWord.length).coerceAtLeast(1)
                val (basePrefixCost, stepCost) = when {
                    stripped.length >= 4 -> 0.08 to 0.022
                    stripped.length == 3 -> 0.16 to 0.032
                    else -> 0.28 to 0.055
                }
                val prefixPenalty = basePrefixCost + min(extraChars, 8) * stepCost
                considerEntryIdx(idx, editCost = prefixPenalty, isPrefix = true)
            }
            if (overlay != null) {
                for (pe in overlay.collectPrefixes(stripped, maxResults = 6)) {
                    val extraChars = (pe.word.length - typedWord.length).coerceAtLeast(1)
                    val (basePrefixCost, stepCost) = when {
                        stripped.length >= 4 -> 0.08 to 0.022
                        stripped.length == 3 -> 0.16 to 0.032
                        else -> 0.28 to 0.055
                    }
                    val prefixPenalty = basePrefixCost + min(extraChars, 8) * stepCost
                    val pf = pe.effectiveOverlayFreq()
                    considerRaw(
                        canonical = pe.word,
                        deFreq = pf,
                        enFreq = pf,
                        isOffensive = false,
                        editCost = prefixPenalty,
                        isPrefix = true,
                        applyPersonalBoost = false,
                    )
                }
            }
        }

        // 5. German compound splitter fallback for unseen compounds or compound typos
        // (e.g., `Streitgesprach` -> `Streitgespräch`, `Tgerapieplatz` -> `Therapieplatz`, `Zahnarzttermi` -> `Zahnarzttermin`)
        if (lower.length >= 7 && languageBias != LanguageBias.EN && !isTypedProtected) {
            val bestNonPrefixCost = bestByDisplay.values
                .filter { !it.isPrefix }
                .minOfOrNull { it.editCost } ?: Double.POSITIVE_INFINITY
            if (bestNonPrefixCost > 0.40) {
                val compounds = GermanCompoundSplitter.suggestCompounds(
                    typedWord = typedWord,
                    trie = trie,
                    layout = layout,
                    allowPossiblyOffensive = allowPossiblyOffensive,
                    maxResults = 4,
                )
                for (cm in compounds) {
                    considerRaw(
                        canonical = cm.canonical,
                        deFreq = cm.estimatedDeFreq,
                        enFreq = 0,
                        isOffensive = false,
                        editCost = cm.editCost,
                        isPrefix = false,
                    )
                }
            }
        }

        // Any bundled spelling at this node (including accents/case variants) takes priority over splitting.
        if (!isTypedProtected && (exactNode < 0 || trie.entryCountOf(exactNode) == 0)) {
            MissedSpaceCorrector.find(typedWord, trie, layout, allowPossiblyOffensive, overlay)?.let { split ->
                considerRaw(
                    canonical = split.text,
                    deFreq = split.deFreq,
                    enFreq = split.enFreq,
                    isOffensive = false,
                    editCost = split.editCost,
                    isPrefix = false,
                    applyPersonalBoost = false,
                    preserveTypedCasing = true,
                )
            }
        }

        return bestByDisplay.values
            .sortedWith(
                compareByDescending<DictCandidate> { it.score }
                    .thenByDescending { max(it.deFreq, it.enFreq) }
                    .thenBy { it.word.length }
            )
            .take(maxCandidates)
    }

    private fun fuzzyBudgetForLength(len: Int): Double = when {
        len <= 2 -> 0.65
        len == 3 -> 0.78
        len <= 5 -> 1.05
        else -> 1.45
    }

    /**
     * Generates collapsed umlaut-stripped variants for typed German ASCII digraphs
     * (`ae`->`a`, `oe`->`o`, `ue`->`u`, `ss`->`s`), capped at 8 variants.
     */
    private fun expandGermanDigraphCollapses(stripped: String): List<String> {
        val positions = ArrayList<Int>(4)
        var i = 0
        while (i + 1 < stripped.length) {
            val a = stripped[i]
            val b = stripped[i + 1]
            val isDigraph = (b == 'e' && (a == 'a' || a == 'o' || a == 'u')) || (a == 's' && b == 's')
            if (isDigraph) {
                positions.add(i)
                i += 2
                if (positions.size >= 3) break
            } else {
                i++
            }
        }
        if (positions.isEmpty()) return emptyList()

        val result = ArrayList<String>((1 shl positions.size) - 1)
        val maskMax = (1 shl positions.size) - 1
        for (mask in 1..maskMax) {
            val sb = StringBuilder(stripped.length)
            var cursor = 0
            for (bit in positions.indices) {
                if ((mask and (1 shl bit)) != 0) {
                    val p = positions[bit]
                    sb.append(stripped, cursor, p + 1)
                    cursor = p + 2
                }
            }
            sb.append(stripped, cursor, stripped.length)
            result.add(sb.toString())
        }
        return result
    }

    private fun computeScore(
        freqNorm: Double,
        editCost: Double,
        isExact: Boolean,
        isPrefix: Boolean,
        deFreq: Int,
        enFreq: Int,
        languageBias: LanguageBias,
    ): Double {
        val editFactor = (1.0 - (editCost / 2.2).coerceIn(0.0, 1.0))
        var score = freqNorm * 0.48 + editFactor * 0.52
        if (isExact) {
            // Only give exact-match boost to common words in the active language; penalize obscure
            // tail entries (e.g. "vers" freq=65) so common completions like "version" (154) rank #1.
            val effFreq = effectiveFreqForLanguage(deFreq, enFreq, languageBias)
            score += if (effFreq >= PROTECTED_WORD_MIN_FREQ) 0.22 else -0.10
        }
        if (isPrefix && editCost > 0.35) score -= 0.04
        // Apply gentle sentence-language preference so English sentences favor English words/casing
        // and German sentences favor German words/noun capitalization.
        when (languageBias) {
            LanguageBias.EN -> {
                if (enFreq >= deFreq && enFreq > 0) score += 0.10
                else if (enFreq == 0) score -= 0.12
            }
            LanguageBias.DE -> {
                if (deFreq >= enFreq && deFreq > 0) score += 0.10
                else if (deFreq == 0) score -= 0.12
            }
            LanguageBias.BOTH -> Unit
        }
        return score
    }

    private fun computeConfidence(
        typedWord: String,
        display: String,
        freqNorm: Double,
        editCost: Double,
        isExact: Boolean,
        isPrefix: Boolean,
        isTypedValid: Boolean,
    ): Double {
        if (isExact) return (0.90 + 0.10 * freqNorm).coerceIn(0.0, 1.0)
        if (isPrefix) return (0.35 + 0.35 * freqNorm - 0.15 * editCost).coerceIn(0.05, 0.70)
        if (isTypedValid) {
            // Never high-confidence auto-commit over an already-valid DE/EN word
            return (0.40 + 0.25 * freqNorm - 0.20 * editCost).coerceIn(0.05, 0.68)
        }
        // Invalid typed word -> length-aware confidence for case/umlaut/apostrophe, 1-edit, and long-word 2-edit fixes
        val len = typedWord.length
        val base = when {
            editCost <= 0.25 -> 0.84 + 0.14 * freqNorm
            editCost <= 0.55 -> 0.76 + 0.20 * freqNorm - 0.10 * editCost
            editCost <= 0.72 -> 0.70 + 0.24 * freqNorm - 0.14 * editCost
            editCost <= 0.96 && len >= 7 -> 0.70 + 0.22 * freqNorm - 0.12 * editCost
            editCost <= 1.05 -> 0.56 + 0.24 * freqNorm - 0.16 * editCost
            else -> 0.44 + 0.24 * freqNorm - 0.18 * editCost
        }
        // Longer words have dramatically fewer typo collisions at a given edit cost
        val lengthBonus = when {
            len >= 7 && editCost <= 0.96 -> 0.08
            len == 6 && editCost <= 0.75 -> 0.06
            len == 5 && editCost <= 0.55 -> 0.04
            len == 5 && editCost <= 0.75 -> 0.01
            else -> 0.0
        }
        val sameDisplayPenalty = if (display.equals(typedWord, ignoreCase = false)) -0.5 else 0.0
        return (base + lengthBonus + sameDisplayPenalty).coerceIn(0.05, 0.99)
    }

    companion object {
        private const val CASE_FOLD_COST = 0.08
        private const val DIGRAPH_FOLD_COST = 0.12
        private const val UMLAUT_STRIP_COST = 0.18
        private const val AUTO_COMMIT_CANDIDATE_FLOOR = 0.76
        /** Minimum frequency (on AOSP 0..255 scale) for a word to hard-block auto-commit in its language. */
        const val PROTECTED_WORD_MIN_FREQ = 90
        private const val MAX_EDIT_WORD_LEN = 26
        private const val MAX_PREFIX_RESULTS = 16

        /**
         * Loads the bilingual dictionary directly from a precompiled MBT1 binary trie stream
         * (gzipped or plain) in ~25-50 ms.
         */
        fun fromBinaryStream(stream: InputStream): BilingualDictionaryEngine {
            return BilingualDictionaryEngine(CompactWordTrie.fromBinaryStream(stream))
        }

        /**
         * Loads the bilingual dictionary from gzipped TSV streams (`word\tfreq[\t1]`).
         */
        fun fromGzipTsvStreams(
            deStream: InputStream?,
            enStream: InputStream?,
        ): BilingualDictionaryEngine {
            val deLines = deStream?.let { readGzipLines(it) }.orEmpty()
            val enLines = enStream?.let { readGzipLines(it) }.orEmpty()
            return fromTsvLines(deLines, enLines)
        }

        /**
         * Builds the engine from in-memory TSV lines (`word\tfreq[\t1]`), ideal for JVM unit tests.
         */
        fun fromTsvLines(
            deLines: Iterable<String>,
            enLines: Iterable<String>,
        ): BilingualDictionaryEngine {
            val exactMap = HashMap<String, Entry>(160_000)

            fun ingest(lines: Iterable<String>, isGerman: Boolean) {
                for (rawLine in lines) {
                    if (rawLine.isEmpty()) continue
                    val tab1 = rawLine.indexOf('\t')
                    if (tab1 <= 0) continue
                    val word = rawLine.substring(0, tab1)
                    val tab2 = rawLine.indexOf('\t', tab1 + 1)
                    val freqStr = if (tab2 < 0) rawLine.substring(tab1 + 1) else rawLine.substring(tab1 + 1, tab2)
                    val freq = freqStr.toIntOrNull() ?: continue
                    if (freq <= 0) continue
                    val offensive = tab2 >= 0 && rawLine.substring(tab2 + 1).trim() == "1"

                    val prev = exactMap[word]
                    if (prev == null) {
                        exactMap[word] = Entry(
                            canonical = word,
                            deFreq = if (isGerman) freq else 0,
                            enFreq = if (isGerman) 0 else freq,
                            isOffensive = offensive,
                        )
                    } else {
                        exactMap[word] = Entry(
                            canonical = word,
                            deFreq = if (isGerman) max(prev.deFreq, freq) else prev.deFreq,
                            enFreq = if (isGerman) prev.enFreq else max(prev.enFreq, freq),
                            isOffensive = prev.isOffensive && offensive,
                        )
                    }
                }
            }

            ingest(deLines, isGerman = true)
            ingest(enLines, isGerman = false)

            return BilingualDictionaryEngine(CompactWordTrie.fromEntries(exactMap.values))
        }

        private fun readGzipLines(stream: InputStream): List<String> {
            val result = ArrayList<String>(120_000)
            val buffered = if (stream.markSupported()) stream else BufferedInputStream(stream, 8192)
            buffered.mark(2)
            val b0 = buffered.read()
            val b1 = buffered.read()
            buffered.reset()
            val isGzip = (b0 == 0x1f && b1 == 0x8b)
            val textStream = if (isGzip) GZIPInputStream(buffered) else buffered
            textStream.use { input ->
                BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        result.add(line)
                        line = reader.readLine()
                    }
                }
            }
            return result
        }
    }
}
