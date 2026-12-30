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

import kotlin.math.max
import kotlin.math.min

internal object MissedSpaceCorrector {
    private const val MIN_PART_LENGTH = 2
    private const val MAX_WORD_LENGTH = 26
    private const val MIN_FIRST_WORD_FREQ = 145
    private const val MIN_SECOND_WORD_FREQ = 120
    private const val OMITTED_SPACE_COST = 0.18
    private const val STRAY_KEY_COST = 0.38

    data class Match(val text: String, val deFreq: Int, val enFreq: Int, val editCost: Double)

    fun find(
        typedWord: String,
        trie: CompactWordTrie,
        layout: KeyProximity.Layout,
        allowPossiblyOffensive: Boolean,
        overlay: PersonalLexiconOverlay?,
    ): Match? {
        if (typedWord.length !in (2 * MIN_PART_LENGTH)..MAX_WORD_LENGTH || typedWord.any { !it.isLetter() }) return null
        var match: Match? = null
        val lastBoundary = typedWord.length - MIN_PART_LENGTH
        for (boundary in MIN_PART_LENGTH..lastBoundary) {
            val first = typedWord.substring(0, boundary)
            val (firstDe, firstEn) = frequencies(first, trie, allowPossiblyOffensive, overlay) ?: continue
            if (max(firstDe, firstEn) < MIN_FIRST_WORD_FREQ) continue

            // Probe the same boundary with an omitted space or one adjacent key in its place.
            for (skipped in 0..1) {
                val secondStart = boundary + skipped
                if (secondStart > lastBoundary) continue
                if (skipped == 1 && !KeyProximity.isNearSpacebar(typedWord[boundary], layout)) continue
                val second = typedWord.substring(secondStart)
                val (secondDe, secondEn) = frequencies(second, trie, allowPossiblyOffensive, overlay) ?: continue
                val deFreq = pairFrequency(firstDe, secondDe)
                val enFreq = pairFrequency(firstEn, secondEn)
                if (deFreq == 0 && enFreq == 0) continue

                // A plausible whole word or a second viable boundary makes the split ambiguous.
                if (match != null) return null
                val joined = first + second
                if (skipped == 1) {
                    val node = trie.findNode(GermanFolding.stripUmlauts(joined))
                    if ((node >= 0 && trie.entryCountOf(node) > 0) ||
                        overlay?.isConfirmedPersonalWord(joined) == true
                    ) return null
                }
                if (GermanCompoundSplitter.isPlausibleNounCompound(joined, trie)) return null

                val editCost = if (skipped == 0) OMITTED_SPACE_COST else STRAY_KEY_COST
                match = Match("$first $second", deFreq, enFreq, editCost)
            }
        }
        return match
    }

    private fun pairFrequency(first: Int, second: Int): Int {
        return if (first >= MIN_FIRST_WORD_FREQ && second >= MIN_SECOND_WORD_FREQ) min(first, second) else 0
    }

    private fun frequencies(
        word: String,
        trie: CompactWordTrie,
        allowPossiblyOffensive: Boolean,
        overlay: PersonalLexiconOverlay?,
    ): Pair<Int, Int>? {
        val node = trie.findNode(GermanFolding.stripUmlauts(word))
        if (node < 0 || trie.entryCountOf(node) == 0) return null
        var de = 0
        var en = 0
        trie.forEachEntryAtNode(node) { entry ->
            if (!allowPossiblyOffensive && trie.isOffensiveAt(entry)) return@forEachEntryAtNode
            if (!trie.wordAt(entry).equals(word, ignoreCase = true)) return@forEachEntryAtNode
            de = max(de, trie.deFreqAt(entry))
            en = max(en, trie.enFreqAt(entry))
        }
        if (max(de, en) < MIN_SECOND_WORD_FREQ || overlay?.isBlocked(word) == true) return null
        return de to en
    }
}
