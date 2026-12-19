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

package de.teamknowledge.myboard.emoji

import android.content.Context
import de.teamknowledge.myboard.nlp.GermanFolding
import dev.patrickgold.florisboard.ime.media.emoji.EmojiCategory
import dev.patrickgold.florisboard.ime.media.emoji.EmojiData
import dev.patrickgold.florisboard.ime.media.emoji.EmojiSet
import dev.patrickgold.florisboard.lib.FlorisLocale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Offline, bilingual (German + English + optional active locale) emoji search index.
 *
 * Merges localized CLDR emoji names and keywords per base emoji while retaining the full
 * [EmojiSet] (including skin-tone variations) so search results support preferred skin tones
 * and long-press variation pickers.
 *
 * Ranking combines:
 * 1. Exact full-name, exact keyword, and exact name-word matches
 * 2. Prefix matches on names, name words, and keywords
 * 3. Substring matches (for queries of length >= 2)
 * 4. German umlaut/eszett folding (`ä`/`ö`/`ü`/`ß` <-> `ae`/`oe`/`ue`/`ss` and `a`/`o`/`u`/`s`)
 * 5. Multi-word AND matching with full-phrase boost (e.g., `"rotes herz"`, `"thumbs up"`, `"heart fire"`)
 * 6. Light Damerau-Levenshtein (distance <= 1) typo fallback for terms of length >= 4
 * 7. Subtle tie-breaking boost for pinned and recently used emojis
 */
class MyboardEmojiSearchIndex private constructor(
    private val entries: List<IndexedEmojiEntry>,
    private val byValue: Map<String, EmojiSet>,
) {
    val size: Int
        get() = entries.size

    fun findSetForValue(value: String): EmojiSet? = byValue[value]

    fun search(
        rawQuery: String,
        limit: Int = DEFAULT_MAX_RESULTS,
        pinnedValues: Set<String> = emptySet(),
        recentValues: Set<String> = emptySet(),
    ): List<EmojiSet> {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty() || limit <= 0) return emptyList()

        val fullLower = trimmed.lowercase(Locale.ROOT)
        val fullDigraph = GermanFolding.foldToAsciiDigraph(fullLower)
        val fullStripped = GermanFolding.stripUmlauts(fullLower)

        val rawTerms = splitQueryTerms(fullLower)
        if (rawTerms.isEmpty()) return emptyList()
        val queryTerms = rawTerms.map { term ->
            NormalizedToken(
                lower = term,
                digraph = GermanFolding.foldToAsciiDigraph(term),
                stripped = GermanFolding.stripUmlauts(term),
            )
        }

        val scored = ArrayList<ScoredEntry>(64)
        for (entry in entries) {
            val score = scoreEntry(
                entry = entry,
                rawTrimmed = trimmed,
                fullLower = fullLower,
                fullDigraph = fullDigraph,
                fullStripped = fullStripped,
                terms = queryTerms,
                pinnedValues = pinnedValues,
                recentValues = recentValues,
            )
            if (score > 0.0) {
                scored.add(ScoredEntry(entry, score))
            }
        }

        if (scored.isEmpty()) return emptyList()

        scored.sortWith(
            compareByDescending<ScoredEntry> { it.score }
                .thenBy { it.entry.orderIndex }
        )

        val count = minOf(limit, scored.size)
        val results = ArrayList<EmojiSet>(count)
        for (i in 0 until count) {
            results.add(scored[i].entry.emojiSet)
        }
        return results
    }

    /**
     * Returns popular fallback emojis (from Smileys & Emotion, or first available entries)
     * for when the search query is empty and emoji history is empty or unavailable.
     */
    fun popularFallback(limit: Int = DEFAULT_POPULAR_LIMIT): List<EmojiSet> {
        if (entries.isEmpty() || limit <= 0) return emptyList()
        val count = minOf(limit, entries.size)
        val results = ArrayList<EmojiSet>(count)
        for (i in 0 until count) {
            results.add(entries[i].emojiSet)
        }
        return results
    }

    private fun scoreEntry(
        entry: IndexedEmojiEntry,
        rawTrimmed: String,
        fullLower: String,
        fullDigraph: String,
        fullStripped: String,
        terms: List<NormalizedToken>,
        pinnedValues: Set<String>,
        recentValues: Set<String>,
    ): Double {
        // Direct emoji glyph match (e.g. pasted or entered emoji)
        if (entry.allValues.contains(rawTrimmed)) {
            return 2.0 + historyBoost(entry, pinnedValues, recentValues)
        }

        var sumScore = 0.0
        for (term in terms) {
            val termScore = scoreTerm(entry, term)
            if (termScore <= 0.0) {
                return 0.0
            }
            sumScore += termScore
        }

        var total = sumScore / terms.size

        // Phrase bonus for multi-word queries when the full phrase matches a name or keyword directly
        if (terms.size > 1) {
            val phraseScore = scorePhrase(entry, fullLower, fullDigraph, fullStripped)
            if (phraseScore > 0.0) {
                total += phraseScore * 0.30
            }
        }

        return total + historyBoost(entry, pinnedValues, recentValues)
    }

    private fun historyBoost(
        entry: IndexedEmojiEntry,
        pinnedValues: Set<String>,
        recentValues: Set<String>,
    ): Double {
        if (pinnedValues.isEmpty() && recentValues.isEmpty()) return 0.0
        for (value in entry.allValues) {
            if (pinnedValues.contains(value)) return PINNED_BOOST
        }
        for (value in entry.allValues) {
            if (recentValues.contains(value)) return RECENT_BOOST
        }
        return 0.0
    }

    private fun scorePhrase(
        entry: IndexedEmojiEntry,
        fullLower: String,
        fullDigraph: String,
        fullStripped: String,
    ): Double {
        var best = 0.0
        for (name in entry.names) {
            best = maxOf(best, matchPhraseToken(name, fullLower, fullDigraph, fullStripped, exactScore = 1.0, prefixScore = 0.80, containsScore = 0.55))
        }
        for (kw in entry.keywords) {
            best = maxOf(best, matchPhraseToken(kw, fullLower, fullDigraph, fullStripped, exactScore = 0.92, prefixScore = 0.72, containsScore = 0.45))
        }
        return best
    }

    private fun matchPhraseToken(
        target: NormalizedToken,
        queryLower: String,
        queryDigraph: String,
        queryStripped: String,
        exactScore: Double,
        prefixScore: Double,
        containsScore: Double,
    ): Double {
        if (target.lower == queryLower) return exactScore
        if (target.digraph == queryDigraph || target.stripped == queryStripped) return exactScore * FOLDED_FACTOR
        if (target.lower.startsWith(queryLower)) return prefixScore
        if (target.digraph.startsWith(queryDigraph) || target.stripped.startsWith(queryStripped)) {
            return prefixScore * FOLDED_FACTOR
        }
        if (target.lower.contains(queryLower)) return containsScore
        if (target.digraph.contains(queryDigraph) || target.stripped.contains(queryStripped)) {
            return containsScore * FOLDED_FACTOR
        }
        return 0.0
    }

    private fun scoreTerm(entry: IndexedEmojiEntry, query: NormalizedToken): Double {
        var best = 0.0
        val qLen = query.lower.length

        // 1. Full localized names
        for (name in entry.names) {
            best = maxOf(
                best,
                matchSingleTarget(
                    target = name,
                    query = query,
                    exactScore = 1.00,
                    prefixBase = 0.80,
                    prefixBonus = 0.12,
                    substringBase = 0.42,
                    substringBonus = 0.14,
                    allowSubstring = qLen >= 2,
                ),
            )
            if (best >= 1.00) return best
        }

        // 2. Keywords
        for (kw in entry.keywords) {
            best = maxOf(
                best,
                matchSingleTarget(
                    target = kw,
                    query = query,
                    exactScore = 0.92,
                    prefixBase = 0.70,
                    prefixBonus = 0.12,
                    substringBase = 0.36,
                    substringBonus = 0.14,
                    allowSubstring = qLen >= 2,
                ),
            )
        }

        // 3. Individual words extracted from localized names (e.g., "heart" in "red heart")
        for (word in entry.nameWords) {
            best = maxOf(
                best,
                matchSingleTarget(
                    target = word,
                    query = query,
                    exactScore = 0.88,
                    prefixBase = 0.68,
                    prefixBonus = 0.12,
                    substringBase = 0.34,
                    substringBonus = 0.12,
                    allowSubstring = qLen >= 3,
                ),
            )
        }

        // 4. Light 1-edit Damerau-Levenshtein typo tolerance when no direct match was found
        if (best == 0.0 && qLen >= MIN_FUZZY_TERM_LENGTH) {
            var fuzzyBest = 0.0
            for (word in entry.fuzzyTargets) {
                if (isWithinEditDistanceOne(query.digraph, word.digraph) ||
                    isWithinEditDistanceOne(query.stripped, word.stripped)
                ) {
                    fuzzyBest = maxOf(fuzzyBest, FUZZY_MATCH_SCORE)
                    break
                }
            }
            best = fuzzyBest
        }

        return best
    }

    private fun matchSingleTarget(
        target: NormalizedToken,
        query: NormalizedToken,
        exactScore: Double,
        prefixBase: Double,
        prefixBonus: Double,
        substringBase: Double,
        substringBonus: Double,
        allowSubstring: Boolean,
    ): Double {
        if (target.lower.isEmpty()) return 0.0

        // Exact match
        if (target.lower == query.lower) return exactScore
        if (target.digraph == query.digraph || target.stripped == query.stripped) {
            return exactScore * FOLDED_FACTOR
        }

        // Prefix match
        if (target.lower.startsWith(query.lower)) {
            val ratio = (query.lower.length.toDouble() / target.lower.length.toDouble()).coerceAtMost(1.0)
            return prefixBase + prefixBonus * ratio
        }
        if (target.digraph.startsWith(query.digraph)) {
            val ratio = (query.digraph.length.toDouble() / target.digraph.length.toDouble()).coerceAtMost(1.0)
            return (prefixBase + prefixBonus * ratio) * FOLDED_FACTOR
        }
        if (target.stripped.startsWith(query.stripped)) {
            val ratio = (query.stripped.length.toDouble() / target.stripped.length.toDouble()).coerceAtMost(1.0)
            return (prefixBase + prefixBonus * ratio) * FOLDED_FACTOR
        }

        // Substring match
        if (allowSubstring) {
            if (target.lower.contains(query.lower)) {
                val ratio = (query.lower.length.toDouble() / target.lower.length.toDouble()).coerceAtMost(1.0)
                return substringBase + substringBonus * ratio
            }
            if (target.digraph.contains(query.digraph)) {
                val ratio = (query.digraph.length.toDouble() / target.digraph.length.toDouble()).coerceAtMost(1.0)
                return (substringBase + substringBonus * ratio) * FOLDED_FACTOR
            }
            if (target.stripped.contains(query.stripped)) {
                val ratio = (query.stripped.length.toDouble() / target.stripped.length.toDouble()).coerceAtMost(1.0)
                return (substringBase + substringBonus * ratio) * FOLDED_FACTOR
            }
        }

        return 0.0
    }

    private data class ScoredEntry(
        val entry: IndexedEmojiEntry,
        val score: Double,
    )

    internal data class NormalizedToken(
        val lower: String,
        val digraph: String,
        val stripped: String,
    )

    internal class IndexedEmojiEntry(
        val orderIndex: Int,
        val emojiSet: EmojiSet,
        val allValues: Set<String>,
        val names: List<NormalizedToken>,
        val keywords: List<NormalizedToken>,
        val nameWords: List<NormalizedToken>,
        val fuzzyTargets: List<NormalizedToken>,
    )

    companion object {
        const val DEFAULT_MAX_RESULTS = 60
        const val DEFAULT_POPULAR_LIMIT = 24

        private const val FOLDED_FACTOR = 0.97
        private const val PINNED_BOOST = 0.04
        private const val RECENT_BOOST = 0.02
        private const val FUZZY_MATCH_SCORE = 0.28
        private const val MIN_FUZZY_TERM_LENGTH = 4

        val Empty = MyboardEmojiSearchIndex(emptyList(), emptyMap())

        private val cachedIndexes = ConcurrentHashMap<String, MyboardEmojiSearchIndex>()

        /**
         * Builds a bilingual search index from one or more [EmojiData] sources (for example,
         * German + English CLDR datasets), optionally filtering each emoji via [isEmojiSupported].
         */
        fun buildFrom(
            datasets: List<EmojiData>,
            isEmojiSupported: (String) -> Boolean = { true },
        ): MyboardEmojiSearchIndex {
            if (datasets.isEmpty()) return Empty

            class Accumulator(
                val orderIndex: Int,
                val emojiSet: EmojiSet,
                val names: LinkedHashSet<String> = LinkedHashSet(4),
                val keywords: LinkedHashSet<String> = LinkedHashSet(16),
            )

            val byBaseValue = LinkedHashMap<String, Accumulator>(2048)
            var nextOrder = 0

            for (data in datasets) {
                for (category in EmojiCategory.entries) {
                    if (category == EmojiCategory.RECENTLY_USED) continue
                    val sets = data.byCategory[category] ?: continue
                    for (emojiSet in sets) {
                        val supported = emojiSet.emojis.filter { isEmojiSupported(it.value) }
                        if (supported.isEmpty()) continue
                        val base = supported.first()
                        val acc = byBaseValue.getOrPut(base.value) {
                            Accumulator(
                                orderIndex = nextOrder++,
                                emojiSet = EmojiSet(supported),
                            )
                        }
                        if (base.name.isNotBlank()) {
                            acc.names.add(base.name.trim())
                        }
                        for (kw in base.keywords) {
                            val cleaned = kw.trim()
                            if (cleaned.isNotEmpty()) {
                                acc.keywords.add(cleaned)
                            }
                        }
                    }
                }
            }

            val entries = ArrayList<IndexedEmojiEntry>(byBaseValue.size)
            for (acc in byBaseValue.values) {
                val normalizedNames = acc.names.map { normalizeToken(it) }
                val normalizedKeywords = acc.keywords.map { normalizeToken(it) }

                val seenNameWords = LinkedHashSet<String>(8)
                val normalizedNameWords = ArrayList<NormalizedToken>(8)
                for (name in acc.names) {
                    for (word in splitNameWords(name)) {
                        if (seenNameWords.add(word)) {
                            normalizedNameWords.add(normalizeToken(word))
                        }
                    }
                }

                // Deduplicated single-word targets for fast 1-edit typo fallback
                val seenFuzzy = LinkedHashSet<String>(16)
                val fuzzyTargets = ArrayList<NormalizedToken>(16)
                for (tok in normalizedNameWords) {
                    if (tok.lower.length >= MIN_FUZZY_TERM_LENGTH - 1 && seenFuzzy.add(tok.digraph)) {
                        fuzzyTargets.add(tok)
                    }
                }
                for (tok in normalizedKeywords) {
                    if (!tok.lower.contains(' ') &&
                        tok.lower.length >= MIN_FUZZY_TERM_LENGTH - 1 &&
                        seenFuzzy.add(tok.digraph)
                    ) {
                        fuzzyTargets.add(tok)
                    }
                }

                val allValues = HashSet<String>(acc.emojiSet.emojis.size * 2)
                for (emoji in acc.emojiSet.emojis) {
                    allValues.add(emoji.value)
                }

                entries.add(
                    IndexedEmojiEntry(
                        orderIndex = acc.orderIndex,
                        emojiSet = acc.emojiSet,
                        allValues = allValues,
                        names = normalizedNames,
                        keywords = normalizedKeywords,
                        nameWords = normalizedNameWords,
                        fuzzyTargets = fuzzyTargets,
                    )
                )
            }

            val byValue = HashMap<String, EmojiSet>(entries.size * 2)
            for (entry in entries) {
                for (value in entry.allValues) {
                    byValue.putIfAbsent(value, entry.emojiSet)
                }
            }

            return MyboardEmojiSearchIndex(entries, byValue)
        }

        /**
         * Loads and caches a bilingual search index combining German, English, and any extra
         * active subtype locales that have bundled emoji metadata assets.
         */
        suspend fun loadBilingual(
            context: Context,
            extraLocales: List<FlorisLocale> = emptyList(),
            cacheSalt: String = "",
            isEmojiSupported: (String) -> Boolean = { true },
        ): MyboardEmojiSearchIndex = withContext(Dispatchers.Default) {
            val locales = LinkedHashSet<FlorisLocale>().apply {
                add(FlorisLocale.from("de"))
                add(FlorisLocale.ENGLISH)
                for (loc in extraLocales) {
                    add(loc)
                }
            }
            val cacheKey = locales.joinToString(",") { it.localeTag() } + "|" + cacheSalt
            cachedIndexes[cacheKey]?.let { return@withContext it }

            val datasets = ArrayList<EmojiData>(locales.size)
            for (locale in locales) {
                val data = EmojiData.get(context, locale)
                if (data.byCategory.values.any { it.isNotEmpty() }) {
                    datasets.add(data)
                }
            }
            if (datasets.isEmpty()) {
                datasets.add(EmojiData.get(context, "ime/media/emoji/root.txt"))
            }

            val index = buildFrom(datasets, isEmojiSupported)
            cachedIndexes[cacheKey] = index
            index
        }

        internal fun normalizeToken(raw: String): NormalizedToken {
            val lower = raw.lowercase(Locale.ROOT)
            return NormalizedToken(
                lower = lower,
                digraph = GermanFolding.foldToAsciiDigraph(lower),
                stripped = GermanFolding.stripUmlauts(lower),
            )
        }

        internal fun splitQueryTerms(lowerQuery: String): List<String> {
            val result = ArrayList<String>(4)
            var start = -1
            for (i in lowerQuery.indices) {
                val ch = lowerQuery[i]
                if (ch.isWhitespace()) {
                    if (start >= 0) {
                        result.add(lowerQuery.substring(start, i))
                        start = -1
                    }
                } else if (start < 0) {
                    start = i
                }
            }
            if (start >= 0) {
                result.add(lowerQuery.substring(start))
            }
            return result
        }

        internal fun splitNameWords(rawName: String): List<String> {
            val lower = rawName.lowercase(Locale.ROOT)
            val result = ArrayList<String>(6)
            var start = -1
            for (i in lower.indices) {
                val ch = lower[i]
                val isWordChar = ch.isLetterOrDigit() || ch == '+'
                if (!isWordChar) {
                    if (start >= 0) {
                        result.add(lower.substring(start, i))
                        start = -1
                    }
                } else if (start < 0) {
                    start = i
                }
            }
            if (start >= 0) {
                result.add(lower.substring(start))
            }
            return result
        }

        /**
         * Fast O(N) check whether [a] and [b] are within Damerau-Levenshtein edit distance 1
         * (single insertion, deletion, substitution, or adjacent transposition).
         */
        internal fun isWithinEditDistanceOne(a: String, b: String): Boolean {
            val lenA = a.length
            val lenB = b.length
            if (abs(lenA - lenB) > 1) return false
            if (a == b) return true

            var i = 0
            while (i < lenA && i < lenB && a[i] == b[i]) {
                i++
            }
            if (i == lenA || i == lenB) {
                // One extra character at the end
                return true
            }

            if (lenA == lenB) {
                // Substitution at i
                if (regionsEqual(a, i + 1, b, i + 1, lenA - i - 1)) return true
                // Adjacent transposition at i, i + 1
                if (i + 1 < lenA && a[i] == b[i + 1] && a[i + 1] == b[i]) {
                    return regionsEqual(a, i + 2, b, i + 2, lenA - i - 2)
                }
                return false
            }

            return if (lenA > lenB) {
                // Deletion from a at i
                regionsEqual(a, i + 1, b, i, lenB - i)
            } else {
                // Insertion into a at i
                regionsEqual(a, i, b, i + 1, lenA - i)
            }
        }

        private fun regionsEqual(a: String, aOffset: Int, b: String, bOffset: Int, length: Int): Boolean {
            for (k in 0 until length) {
                if (a[aOffset + k] != b[bOffset + k]) return false
            }
            return true
        }
    }
}
