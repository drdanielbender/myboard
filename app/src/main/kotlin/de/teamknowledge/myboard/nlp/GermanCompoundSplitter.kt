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

import java.util.Locale
import kotlin.math.min

/**
 * Lightweight German compound-word splitter and typo reconstructor (decompounding).
 *
 * German forms productive noun/adjective compounds (`Streitgespräch`, `Therapieplatz`,
 * `Zahnarzttermin`, `Urlaubsantrag`) that cannot all be enumerated in a static dictionary.
 * When full-word lookup finds no strong match for a word of length >= 7, this splitter:
 *
 * 1. Tries clean (umlaut-folded) 2-part splits with standard German Fugenlaute
 *    (`""`, `"s"`, `"es"`, `"n"`, `"en"`, `"e"`, `"er"`), e.g. `Streitgesprach` -> `Streitgespräch`.
 * 2. If no clean split matches, allows a tight 1-edit keyboard-proximity fix on one constituent
 *    while requiring the other constituent to be an exact, common German word, e.g.
 *    `Tgerapieplatz` -> `Therapie` + `Platz` -> `Therapieplatz`.
 */
object GermanCompoundSplitter {
    data class CompoundMatch(
        val canonical: String,
        val editCost: Double,
        val estimatedDeFreq: Int,
    )

    private val FUGENLAUTE = arrayOf("", "s", "es", "n", "en", "e", "er")
    private const val MIN_WORD_LEN = 7
    private const val MAX_WORD_LEN = 30
    private const val MIN_PART_LEN = 3
    private const val MIN_FUZZY_PART_LEN = 4
    private const val MIN_CLEAN_DE_FREQ = 72
    private const val MIN_FUZZY_ANCHOR_DE_FREQ = 85
    private const val MIN_FUZZY_CORRECTED_DE_FREQ = 80
    private const val MAX_PART_FUZZY_BUDGET = 0.72
    private const val MAX_PART_EXPANSIONS = 380
    private const val COMPOUND_BASE_PENALTY = 0.10
    private const val COMPOUND_FUZZY_PENALTY = 0.12

    /** Checks whether an apparent missed space could be part of a productive German noun compound. */
    internal fun isPlausibleNounCompound(word: String, trie: CompactWordTrie): Boolean {
        val lower = word.lowercase(Locale.GERMAN)
        val stripped = GermanFolding.stripUmlauts(lower)
        if (stripped.length !in MIN_WORD_LEN..MAX_WORD_LEN || stripped.length != lower.length) return false
        val hasNounCasing = word.first().isUpperCase() &&
            (word.drop(1).all { it.isLowerCase() } || word.all { it.isUpperCase() })

        for (split in MIN_PART_LEN..(stripped.length - MIN_PART_LEN)) {
            val leftEntry = bestGermanPartEntry(
                trie, stripped.substring(0, split), MIN_CLEAN_DE_FREQ, allowPossiblyOffensive = true,
            ) ?: continue
            val left = trie.wordAt(leftEntry)
            if (!left.equals(lower.substring(0, split), ignoreCase = true)) continue
            if (!hasNounCasing && !left.first().isUpperCase()) continue

            for (fuge in FUGENLAUTE) {
                val rightStart = split + fuge.length
                if (stripped.length - rightStart < MIN_PART_LEN || !lower.startsWith(fuge, split)) continue
                val rightEntry = bestGermanPartEntry(
                    trie, stripped.substring(rightStart), MIN_CLEAN_DE_FREQ, allowPossiblyOffensive = true,
                ) ?: continue
                val right = trie.wordAt(rightEntry)
                if (right.first().isUpperCase() && right.equals(lower.substring(rightStart), ignoreCase = true)) return true
            }
        }
        return false
    }

    fun suggestCompounds(
        typedWord: String,
        trie: CompactWordTrie,
        layout: KeyProximity.Layout,
        allowPossiblyOffensive: Boolean,
        maxResults: Int = 4,
    ): List<CompoundMatch> {
        val len = typedWord.length
        if (len < MIN_WORD_LEN || len > MAX_WORD_LEN) return emptyList()

        val typedLower = typedWord.lowercase(Locale.GERMAN)
        val stripped = GermanFolding.stripUmlauts(typedLower)
        if (stripped.length < MIN_WORD_LEN) return emptyList()

        val bestByCanonical = HashMap<String, CompoundMatch>(8)

        fun recordCandidate(
            leftWord: String,
            leftDeFreq: Int,
            fuge: String,
            rightWord: String,
            rightDeFreq: Int,
            penalty: Double,
        ) {
            val compound = buildCompoundWord(leftWord, fuge, rightWord)
            val compoundLower = compound.lowercase(Locale.GERMAN)
            if (compound == typedWord) return
            val rawDist = KeyProximity.weightedDamerauLevenshtein(
                a = typedLower,
                b = compoundLower,
                layout = layout,
                maxCost = 1.25,
            )
            if (rawDist.isInfinite()) return
            val totalCost = rawDist + penalty
            val estFreq = (min(leftDeFreq, rightDeFreq) - 20).coerceIn(55, 130)
            val prev = bestByCanonical[compound]
            if (prev == null || totalCost < prev.editCost || (totalCost == prev.editCost && estFreq > prev.estimatedDeFreq)) {
                bestByCanonical[compound] = CompoundMatch(
                    canonical = compound,
                    editCost = totalCost,
                    estimatedDeFreq = estFreq,
                )
            }
        }

        // Phase 1: Clean 2-part splits (both halves match umlaut-stripped trie nodes directly)
        val sLen = stripped.length
        for (split in MIN_PART_LEN..(sLen - MIN_PART_LEN)) {
            val leftKey = stripped.substring(0, split)
            val leftEntry = bestGermanPartEntry(trie, leftKey, MIN_CLEAN_DE_FREQ, allowPossiblyOffensive)
                ?: continue
            val leftWord = trie.wordAt(leftEntry)
            val leftFreq = trie.deFreqAt(leftEntry)

            for (fuge in FUGENLAUTE) {
                if (fuge.isNotEmpty() && split < 4) continue
                val rightStart = split + fuge.length
                if (sLen - rightStart < MIN_PART_LEN) continue
                if (fuge.isNotEmpty() && !stripped.startsWith(fuge, split)) continue

                val rightKey = stripped.substring(rightStart)
                val rightEntry = bestGermanPartEntry(trie, rightKey, MIN_CLEAN_DE_FREQ, allowPossiblyOffensive)
                    ?: continue
                val rightWord = trie.wordAt(rightEntry)
                val rightFreq = trie.deFreqAt(rightEntry)
                recordCandidate(leftWord, leftFreq, fuge, rightWord, rightFreq, COMPOUND_BASE_PENALTY)
            }
        }

        val bestCleanCost = bestByCanonical.values.minOfOrNull { it.editCost } ?: Double.POSITIVE_INFINITY

        // Phase 2: 1-part fuzzy typo + 1-part exact anchor (e.g. `Tgerapieplatz` -> `Therapieplatz`)
        if (bestCleanCost > 0.35) {
            // 2a. Right anchor exact, left part fuzzy (handles typos in the first half)
            for (split in MIN_FUZZY_PART_LEN..(sLen - MIN_FUZZY_PART_LEN)) {
                for (fuge in FUGENLAUTE) {
                    val rightStart = split + fuge.length
                    if (sLen - rightStart < MIN_FUZZY_PART_LEN) continue
                    if (fuge.isNotEmpty() && !stripped.startsWith(fuge, split)) continue
                    val rightKey = stripped.substring(rightStart)
                    val rightEntry = bestGermanPartEntry(trie, rightKey, MIN_FUZZY_ANCHOR_DE_FREQ, allowPossiblyOffensive)
                        ?: continue
                    val rightWord = trie.wordAt(rightEntry)
                    val rightFreq = trie.deFreqAt(rightEntry)
                    val leftRaw = stripped.substring(0, split)

                    trie.searchFuzzy(
                        strippedQuery = leftRaw,
                        layout = layout,
                        maxBudget = MAX_PART_FUZZY_BUDGET,
                        maxExpansions = MAX_PART_EXPANSIONS,
                        minEffectiveCutoffWhenExactFound = 0.55,
                    ) { nodeIdx, _ ->
                        val leftEntry = bestGermanEntryAtNode(trie, nodeIdx, MIN_FUZZY_CORRECTED_DE_FREQ, allowPossiblyOffensive)
                        if (leftEntry >= 0) {
                            recordCandidate(
                                leftWord = trie.wordAt(leftEntry),
                                leftDeFreq = trie.deFreqAt(leftEntry),
                                fuge = fuge,
                                rightWord = rightWord,
                                rightDeFreq = rightFreq,
                                penalty = COMPOUND_FUZZY_PENALTY,
                            )
                        }
                    }
                }
            }

            // 2b. Left anchor exact, right part fuzzy (handles typos in the second half)
            for (split in MIN_FUZZY_PART_LEN..(sLen - MIN_FUZZY_PART_LEN)) {
                val leftKey = stripped.substring(0, split)
                val leftEntry = bestGermanPartEntry(trie, leftKey, MIN_FUZZY_ANCHOR_DE_FREQ, allowPossiblyOffensive)
                    ?: continue
                val leftWord = trie.wordAt(leftEntry)
                val leftFreq = trie.deFreqAt(leftEntry)

                for (fuge in FUGENLAUTE) {
                    val rightStart = split + fuge.length
                    if (sLen - rightStart < MIN_FUZZY_PART_LEN) continue
                    if (fuge.isNotEmpty() && !stripped.startsWith(fuge, split)) continue
                    val rightRaw = stripped.substring(rightStart)

                    trie.searchFuzzy(
                        strippedQuery = rightRaw,
                        layout = layout,
                        maxBudget = MAX_PART_FUZZY_BUDGET,
                        maxExpansions = MAX_PART_EXPANSIONS,
                        minEffectiveCutoffWhenExactFound = 0.55,
                    ) { nodeIdx, _ ->
                        val rightEntry = bestGermanEntryAtNode(trie, nodeIdx, MIN_FUZZY_CORRECTED_DE_FREQ, allowPossiblyOffensive)
                        if (rightEntry >= 0) {
                            recordCandidate(
                                leftWord = leftWord,
                                leftDeFreq = leftFreq,
                                fuge = fuge,
                                rightWord = trie.wordAt(rightEntry),
                                rightDeFreq = trie.deFreqAt(rightEntry),
                                penalty = COMPOUND_FUZZY_PENALTY,
                            )
                        }
                    }
                }
            }
        }

        if (bestByCanonical.isEmpty()) return emptyList()
        return bestByCanonical.values
            .sortedWith(
                compareBy<CompoundMatch> { it.editCost }
                    .thenByDescending { it.estimatedDeFreq }
            )
            .take(maxResults)
    }

    private fun bestGermanPartEntry(
        trie: CompactWordTrie,
        strippedKey: String,
        minDeFreq: Int,
        allowPossiblyOffensive: Boolean,
    ): Int? {
        val node = trie.findNode(strippedKey)
        if (node < 0) return null
        val idx = bestGermanEntryAtNode(trie, node, minDeFreq, allowPossiblyOffensive)
        return if (idx >= 0) idx else null
    }

    private fun bestGermanEntryAtNode(
        trie: CompactWordTrie,
        nodeIdx: Int,
        minDeFreq: Int,
        allowPossiblyOffensive: Boolean,
    ): Int {
        var bestIdx = -1
        var bestDeFreq = minDeFreq - 1
        trie.forEachEntryAtNode(nodeIdx) { idx ->
            if (!allowPossiblyOffensive && trie.isOffensiveAt(idx)) return@forEachEntryAtNode
            val deFreq = trie.deFreqAt(idx)
            val enFreq = trie.enFreqAt(idx)
            // Require strong German signal so English words aren't glued into bogus compounds
            if (deFreq >= minDeFreq && (deFreq >= enFreq || deFreq >= 98)) {
                if (deFreq > bestDeFreq) {
                    bestDeFreq = deFreq
                    bestIdx = idx
                }
            }
        }
        return bestIdx
    }

    private fun buildCompoundWord(left: String, fuge: String, right: String): String {
        val rightLower = right.lowercase(Locale.GERMAN)
        val leftLower = left.lowercase(Locale.GERMAN)
        val isNounCompound = right.isNotEmpty() && right[0].isUpperCase()
        return if (isNounCompound) {
            leftLower[0].uppercaseChar() + leftLower.substring(1) + fuge + rightLower
        } else {
            leftLower + fuge + rightLower
        }
    }
}
