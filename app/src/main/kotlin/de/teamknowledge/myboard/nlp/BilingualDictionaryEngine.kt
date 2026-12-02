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
 * Designed for <2 ms interactive lookups and ~15-20 MB heap footprint on 4 GB devices:
 * - Exact case-sensitive & case-folded lookup across both DE and EN simultaneously
 * - German umlaut/eszett folding (`fuer` -> `für`, `fur` -> `für`, `strasse` -> `Straße`)
 * - German noun capitalization (`haus` -> `Haus`) without clobbering valid lowercase DE/EN words (`gift`, `essen`, `war`, `die`)
 * - Keyboard-proximity weighted 1-edit neighborhood (transpositions, substitutions, insertions, deletions)
 * - Sorted binary-search prefix completions
 * - Top-frequency banded 2-edit fallback when 1-edit yields too few corrections
 */
class BilingualDictionaryEngine private constructor(
    private val exactMap: HashMap<String, Entry>,
    private val lowerMap: HashMap<String, List<Entry>>,
    private val digraphMap: HashMap<String, List<Entry>>,
    private val strippedMap: HashMap<String, List<Entry>>,
    private val sortedLowerKeys: Array<String>,
    private val topFreqByLength: Array<Array<String>>,
) {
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

    val size: Int get() = exactMap.size

    /**
     * Returns true if [word] is an exact valid word in either German or English.
     *
     * Note on German noun capitalization:
     * - If the user typed `haus` (lowercase) and only `Haus` exists in DE (and `haus` is not in EN),
     *   this returns `false` so `Haus` can be suggested/corrected.
     * - If the user typed `gift` (lowercase), it exists in EN (`gift`), so this returns `true` and
     *   auto-commit will NOT clobber it into German `Gift`.
     * - If the user typed `The` or `THE` (sentence-initial or ALL CAPS), and lowercase `the` is valid,
     *   this returns `true`.
     */
    fun isValidWord(word: String, allowPossiblyOffensive: Boolean = false): Boolean {
        if (word.isEmpty()) return false
        exactMap[word]?.let { if (allowPossiblyOffensive || !it.isOffensive) return true }
        // Accept TitleCase or ALL CAPS forms of valid lowercase words (e.g. sentence-initial "The", "Heute")
        val isTitleOrUpper = word[0].isUpperCase() && (
            word.length == 1 ||
                word.substring(1).all { !it.isLetter() || it.isLowerCase() } ||
                word.all { !it.isLetter() || it.isUpperCase() }
            )
        if (isTitleOrUpper) {
            val lower = word.lowercase(Locale.ROOT)
            exactMap[lower]?.let { if (allowPossiblyOffensive || !it.isOffensive) return true }
        }
        return false
    }

    /**
     * Returns `(deFreq, enFreq)` for [word] (exact match, or lowercase match for TitleCase/ALLCAPS).
     */
    fun getLanguageFrequencies(word: String): Pair<Int, Int> {
        if (word.isEmpty()) return 0 to 0
        exactMap[word]?.let { return it.deFreq to it.enFreq }
        val lower = word.lowercase(Locale.ROOT)
        exactMap[lower]?.let { return it.deFreq to it.enFreq }
        val entries = lowerMap[lower] ?: return 0 to 0
        val bestDe = entries.maxOfOrNull { it.deFreq } ?: 0
        val bestEn = entries.maxOfOrNull { it.enFreq } ?: 0
        return bestDe to bestEn
    }

    /**
     * Returns true if [word] is a *protected* common valid word in the active [languageBias]
     * (i.e. auto-commit should NOT overwrite it).
     *
     * - Respects [languageBias]: in an English sentence, German-only words do not block English
     *   completions (e.g. `"this is the new vers"` -> `"version"`, `"I want to ins"` -> `"instead"`).
     * - Requires frequency >= [PROTECTED_WORD_MIN_FREQ] so obscure tail dictionary fragments
     *   (e.g. rare EN `"vers"` at freq 65 vs `"version"` at freq 154) do not block obvious
     *   completions/corrections, while all normal words (`the`, `gift`, `hat`, `bus`, `essen`, `Termin`)
     *   remain strictly protected.
     */
    fun isProtectedValidWord(
        word: String,
        languageBias: LanguageBias = LanguageBias.BOTH,
        allowPossiblyOffensive: Boolean = false,
    ): Boolean {
        val entry = lookupExactOrTitleCaseEntry(word, allowPossiblyOffensive) ?: return false
        val effFreq = effectiveFreqForLanguage(entry, languageBias)
        return effFreq >= PROTECTED_WORD_MIN_FREQ
    }

    private fun lookupExactOrTitleCaseEntry(
        word: String,
        allowPossiblyOffensive: Boolean,
    ): Entry? {
        if (word.isEmpty()) return null
        exactMap[word]?.let { if (allowPossiblyOffensive || !it.isOffensive) return it }
        val isTitleOrUpper = word[0].isUpperCase() && (
            word.length == 1 ||
                word.substring(1).all { !it.isLetter() || it.isLowerCase() } ||
                word.all { !it.isLetter() || it.isUpperCase() }
            )
        if (isTitleOrUpper) {
            val lower = word.lowercase(Locale.ROOT)
            exactMap[lower]?.let { if (allowPossiblyOffensive || !it.isOffensive) return it }
        }
        return null
    }

    private fun effectiveFreqForLanguage(entry: Entry, languageBias: LanguageBias): Int = when (languageBias) {
        LanguageBias.DE -> entry.deFreq
        LanguageBias.EN -> entry.enFreq
        LanguageBias.BOTH -> entry.maxFreq
    }

    /**
     * Normalized frequency in `[0.0, 1.0]` for [word] across DE and EN, or `0.0` if absent.
     */
    fun getFrequency(word: String): Double {
        val exact = exactMap[word]
        if (exact != null) return exact.maxFreq / 255.0
        val entries = lowerMap[word.lowercase(Locale.ROOT)] ?: return 0.0
        val best = entries.maxOfOrNull { it.maxFreq } ?: 0
        return best / 255.0
    }

    /**
     * Returns all canonical words in the dictionary (for FlorisBoard `SuggestionProvider` interop).
     */
    fun allWords(): List<String> = exactMap.keys.toList()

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
    ): List<DictCandidate> {
        if (typedWord.isEmpty() || maxCandidates <= 0) return emptyList()
        // Do not spell-correct numbers, URLs, emails, or pure punctuation
        if (!typedWord.any { it.isLetter() } || typedWord.any { it.isDigit() || it == '@' || it == '/' }) {
            return emptyList()
        }

        val lower = typedWord.lowercase(Locale.ROOT)
        val isTypedProtected = isProtectedValidWord(typedWord, languageBias, allowPossiblyOffensive)
        val bestByDisplay = HashMap<String, DictCandidate>(32)

        fun consider(entry: Entry, editCost: Double, isPrefix: Boolean) {
            if (!allowPossiblyOffensive && entry.isOffensive) return
            val display = GermanFolding.applyCaseStyle(typedWord, entry.canonical, sentenceStart)
            val isExact = display == typedWord
            val effFreq = effectiveFreqForLanguage(entry, languageBias)
            val baseFreq = if (effFreq > 0) effFreq else entry.maxFreq
            val freqNorm = (baseFreq / 255.0).coerceIn(0.0, 1.0)
            val score = computeScore(
                freqNorm = freqNorm,
                editCost = editCost,
                isExact = isExact,
                isPrefix = isPrefix,
                entry = entry,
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
                deFreq = entry.deFreq,
                enFreq = entry.enFreq,
            )
            val existing = bestByDisplay[display]
            if (existing == null || candidate.score > existing.score) {
                bestByDisplay[display] = candidate
            }
        }

        // 1. Exact & case-folded lookup (e.g., `haus` -> `Haus`, `the` -> `the`, `essen` -> `essen`/`Essen`)
        lowerMap[lower]?.forEach { entry ->
            val cost = when {
                entry.canonical == typedWord -> 0.0
                GermanFolding.applyCaseStyle(typedWord, entry.canonical, sentenceStart) == typedWord -> 0.0
                else -> CASE_FOLD_COST
            }
            consider(entry, editCost = cost, isPrefix = false)
        }

        // 2. German umlaut/eszett digraph folding (`fuer` -> `für`, `strasse` -> `Straße`, `ueber` -> `über`)
        val digraph = GermanFolding.foldToAsciiDigraph(lower)
        digraphMap[digraph]?.forEach { entry ->
            if (!entry.canonical.equals(typedWord, ignoreCase = true)) {
                consider(entry, editCost = DIGRAPH_FOLD_COST, isPrefix = false)
            }
        }

        // 3. Umlaut-omitted lookup (`fur` -> `für`, `mussen` -> `müssen`, `uber` -> `über`, `schon` -> `schön`)
        val stripped = GermanFolding.stripUmlauts(lower)
        strippedMap[stripped]?.forEach { entry ->
            if (!entry.canonical.equals(typedWord, ignoreCase = true)) {
                consider(entry, editCost = UMLAUT_STRIP_COST, isPrefix = false)
            }
        }

        // 4. 1-edit typo neighborhood (transposition, deletion, substitution, insertion)
        if (lower.length in 2..MAX_EDIT_WORD_LEN) {
            generateOneEditMatches(lower, layout) { entry, editCost ->
                consider(entry, editCost = editCost, isPrefix = false)
            }
        }

        // 5. Prefix completions via binary search on sortedLowerKeys
        if (lower.length >= 2) {
            collectPrefixCompletions(lower, allowPossiblyOffensive) { entry ->
                val extraChars = (entry.canonical.length - lower.length).coerceAtLeast(1)
                val (basePrefixCost, stepCost) = when {
                    lower.length >= 4 -> 0.08 to 0.022
                    lower.length == 3 -> 0.16 to 0.032
                    else -> 0.28 to 0.055
                }
                val prefixPenalty = basePrefixCost + min(extraChars, 8) * stepCost
                consider(entry, editCost = prefixPenalty, isPrefix = true)
            }
        }

        // 6. Banded 2-edit fallback on top-frequency words if we have fewer than 3 non-prefix candidates
        val nonPrefixCount = bestByDisplay.values.count { !it.isPrefix }
        if (lower.length in 4..MAX_TWO_EDIT_LEN && nonPrefixCount < 3) {
            collectTwoEditFallback(lower, layout, allowPossiblyOffensive) { entry, editCost ->
                consider(entry, editCost = editCost, isPrefix = false)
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

    private inline fun generateOneEditMatches(
        lower: String,
        layout: KeyProximity.Layout,
        onMatch: (Entry, Double) -> Unit,
    ) {
        val len = lower.length
        val buf = CharArray(len + 1)

        // 4a. Adjacent transpositions (len - 1)
        lower.toCharArray(buf, 0, 0, len)
        for (i in 0 until len - 1) {
            if (buf[i] == buf[i + 1]) continue
            val tmp = buf[i]
            buf[i] = buf[i + 1]
            buf[i + 1] = tmp
            val probe = String(buf, 0, len)
            lowerMap[probe]?.forEach { onMatch(it, KeyProximity.TRANSPOSITION_COST) }
            digraphMap[probe]?.forEach { onMatch(it, KeyProximity.TRANSPOSITION_COST + DIGRAPH_FOLD_COST) }
            // restore
            buf[i + 1] = buf[i]
            buf[i] = tmp
        }

        // 4b. Deletions (user typed an extra char: `hauss` -> `Haus`, `thee` -> `the`)
        if (len >= 3) {
            for (i in 0 until len) {
                var k = 0
                for (j in 0 until len) {
                    if (j != i) buf[k++] = lower[j]
                }
                val probe = String(buf, 0, len - 1)
                lowerMap[probe]?.forEach { onMatch(it, KeyProximity.INSERT_DELETE_COST) }
                digraphMap[probe]?.forEach { onMatch(it, KeyProximity.INSERT_DELETE_COST + DIGRAPH_FOLD_COST) }
            }
        }

        // 4c. Substitutions (weighted by QWERTZ/QWERTY proximity)
        lower.toCharArray(buf, 0, 0, len)
        for (i in 0 until len) {
            val orig = buf[i]
            for (ch in EDIT_ALPHABET) {
                if (ch == orig) continue
                buf[i] = ch
                val probe = String(buf, 0, len)
                val entries = lowerMap[probe]
                if (entries != null) {
                    val cost = KeyProximity.substitutionCost(orig, ch, layout)
                    for (entry in entries) {
                        onMatch(entry, cost)
                    }
                }
            }
            buf[i] = orig
        }

        // 4d. Insertions (user missed a char: `vieleicht` -> `vielleicht`, `dont` -> `don't`)
        for (pos in 0..len) {
            for (j in 0 until pos) buf[j] = lower[j]
            for (j in pos until len) buf[j + 1] = lower[j]
            for (ch in EDIT_ALPHABET) {
                buf[pos] = ch
                val probe = String(buf, 0, len + 1)
                val entries = lowerMap[probe]
                if (entries != null) {
                    val cost = if (ch == '\'') KeyProximity.APOSTROPHE_INSERT_COST else KeyProximity.INSERT_DELETE_COST
                    for (entry in entries) {
                        onMatch(entry, cost)
                    }
                }
            }
        }
    }

    private inline fun collectPrefixCompletions(
        prefix: String,
        allowPossiblyOffensive: Boolean,
        onMatch: (Entry) -> Unit,
    ) {
        val keys = sortedLowerKeys
        if (keys.isEmpty()) return
        var idx = keys.binarySearch(prefix)
        if (idx < 0) idx = -(idx + 1)

        // Collect up to PREFIX_SCAN_LIMIT matching keys and keep the top frequencies
        val bestEntries = ArrayList<Entry>(16)
        var scanned = 0
        while (idx < keys.size && scanned < PREFIX_SCAN_LIMIT) {
            val key = keys[idx]
            if (!key.startsWith(prefix)) break
            if (key.length > prefix.length) {
                lowerMap[key]?.forEach { entry ->
                    if (allowPossiblyOffensive || !entry.isOffensive) {
                        bestEntries.add(entry)
                    }
                }
            }
            idx++
            scanned++
        }
        if (bestEntries.isEmpty()) return
        bestEntries.sortByDescending { it.maxFreq }
        val limit = min(bestEntries.size, MAX_PREFIX_RESULTS)
        for (i in 0 until limit) {
            onMatch(bestEntries[i])
        }
    }

    private inline fun collectTwoEditFallback(
        lower: String,
        layout: KeyProximity.Layout,
        allowPossiblyOffensive: Boolean,
        onMatch: (Entry, Double) -> Unit,
    ) {
        val minLen = max(2, lower.length - 2)
        val maxLen = min(topFreqByLength.size - 1, lower.length + 2)
        for (len in minLen..maxLen) {
            val bucket = topFreqByLength[len]
            for (candLower in bucket) {
                // Fast first-or-second character filter to skip obvious non-matches
                if (candLower[0] != lower[0] &&
                    candLower[0] != lower[1] &&
                    lower[0] != candLower[1]
                ) {
                    continue
                }
                val dist = KeyProximity.weightedDamerauLevenshtein(
                    a = lower,
                    b = candLower,
                    layout = layout,
                    maxCost = TWO_EDIT_MAX_COST,
                )
                if (dist <= TWO_EDIT_MAX_COST) {
                    lowerMap[candLower]?.forEach { entry ->
                        if (allowPossiblyOffensive || !entry.isOffensive) {
                            onMatch(entry, dist)
                        }
                    }
                }
            }
        }
    }

    private fun computeScore(
        freqNorm: Double,
        editCost: Double,
        isExact: Boolean,
        isPrefix: Boolean,
        entry: Entry,
        languageBias: LanguageBias,
    ): Double {
        val editFactor = (1.0 - (editCost / 2.2).coerceIn(0.0, 1.0))
        var score = freqNorm * 0.48 + editFactor * 0.52
        if (isExact) {
            // Only give exact-match boost to common words in the active language; penalize obscure
            // tail entries (e.g. "vers" freq=65) so common completions like "version" (154) rank #1.
            val effFreq = effectiveFreqForLanguage(entry, languageBias)
            score += if (effFreq >= PROTECTED_WORD_MIN_FREQ) 0.22 else -0.10
        }
        if (isPrefix && editCost > 0.35) score -= 0.04
        // Apply gentle sentence-language preference so English sentences favor English words/casing
        // and German sentences favor German words/noun capitalization.
        when (languageBias) {
            LanguageBias.EN -> {
                if (entry.enFreq >= entry.deFreq && entry.enFreq > 0) score += 0.10
                else if (entry.enFreq == 0) score -= 0.12
            }
            LanguageBias.DE -> {
                if (entry.deFreq >= entry.enFreq && entry.deFreq > 0) score += 0.10
                else if (entry.deFreq == 0) score -= 0.12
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
        // Invalid typed word -> high confidence for clean case/umlaut/apostrophe or close 1-edit fix
        val base = when {
            editCost <= 0.25 -> 0.84 + 0.14 * freqNorm
            editCost <= 0.55 -> 0.74 + 0.22 * freqNorm - 0.10 * editCost
            editCost <= 0.80 -> 0.66 + 0.24 * freqNorm - 0.18 * editCost
            else -> 0.45 + 0.25 * freqNorm - 0.20 * editCost
        }
        // Slightly boost longer words where 1-edit collisions are much rarer
        val lengthBonus = if (typedWord.length >= 5 && editCost <= 0.75) 0.04 else 0.0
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
        private const val MAX_EDIT_WORD_LEN = 24
        private const val MAX_TWO_EDIT_LEN = 20
        private const val TWO_EDIT_MAX_COST = 1.65
        private const val PREFIX_SCAN_LIMIT = 4096
        private const val MAX_PREFIX_RESULTS = 12
        private const val TOP_FREQ_FALLBACK_LIMIT = 12000

        private val EDIT_ALPHABET = charArrayOf(
            'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm',
            'n', 'o', 'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z',
            'ä', 'ö', 'ü', 'ß', '\'',
        )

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

            val lowerTmp = HashMap<String, ArrayList<Entry>>(exactMap.size)
            val digraphTmp = HashMap<String, ArrayList<Entry>>(32_000)
            val strippedTmp = HashMap<String, ArrayList<Entry>>(32_000)

            for (entry in exactMap.values) {
                val lower = entry.canonical.lowercase(Locale.ROOT)
                lowerTmp.getOrPut(lower) { ArrayList(1) }.add(entry)

                val digraph = GermanFolding.foldToAsciiDigraph(lower)
                if (digraph != lower) {
                    digraphTmp.getOrPut(digraph) { ArrayList(1) }.add(entry)
                }

                val stripped = GermanFolding.stripUmlauts(lower)
                if (stripped != lower) {
                    strippedTmp.getOrPut(stripped) { ArrayList(1) }.add(entry)
                }
            }

            val lowerMap = HashMap<String, List<Entry>>(lowerTmp.size)
            for ((k, v) in lowerTmp) {
                v.sortByDescending { it.maxFreq }
                lowerMap[k] = v
            }
            val digraphMap = HashMap<String, List<Entry>>(digraphTmp.size)
            for ((k, v) in digraphTmp) {
                v.sortByDescending { it.maxFreq }
                digraphMap[k] = v
            }
            val strippedMap = HashMap<String, List<Entry>>(strippedTmp.size)
            for ((k, v) in strippedTmp) {
                v.sortByDescending { it.maxFreq }
                strippedMap[k] = v
            }

            val sortedLowerKeys = lowerMap.keys.toTypedArray()
            sortedLowerKeys.sort()

            // Build top-frequency length buckets for fast 2-edit fallback
            val topPairs = lowerMap.entries
                .asSequence()
                .filter { it.key.length in 2..MAX_TWO_EDIT_LEN }
                .map { it.key to it.value[0].maxFreq }
                .sortedByDescending { it.second }
                .take(TOP_FREQ_FALLBACK_LIMIT)
                .toList()

            val bucketLists = Array(MAX_TWO_EDIT_LEN + 1) { ArrayList<String>() }
            for ((key, _) in topPairs) {
                bucketLists[key.length].add(key)
            }
            val topFreqByLength = Array(MAX_TWO_EDIT_LEN + 1) { len ->
                bucketLists[len].toTypedArray()
            }

            return BilingualDictionaryEngine(
                exactMap = exactMap,
                lowerMap = lowerMap,
                digraphMap = digraphMap,
                strippedMap = strippedMap,
                sortedLowerKeys = sortedLowerKeys,
                topFreqByLength = topFreqByLength,
            )
        }

        private fun readGzipLines(stream: InputStream): List<String> {
            val result = ArrayList<String>(75_000)
            val buffered = if (stream.markSupported()) stream else java.io.BufferedInputStream(stream, 8192)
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
