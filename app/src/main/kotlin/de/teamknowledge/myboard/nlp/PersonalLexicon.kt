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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * A single word entry in Myboard's local personal lexicon.
 *
 * - `confirmed == true && !blocked`: Active learned word (protected from autocorrect, eligible for
 *   prefix completion and typo correction, shown in Manage Learned Words UI).
 * - `confirmed == false && !blocked`: Staged pending word seen once; requires deliberate reuse in a
 *   subsequent session before promoting to `confirmed` (prevents learning one-off typos).
 * - `blocked == true`: Explicitly removed/blocked word via Smartbar long-press or Settings UI;
 *   suppressed from Stage 1 and Stage 2 suggestions.
 */
data class PersonalWordEntry(
    val word: String,
    val stripped: String = GermanFolding.stripUmlauts(word),
    val count: Int = 1,
    val confirmed: Boolean = false,
    val blocked: Boolean = false,
    val lastUsedMs: Long = System.currentTimeMillis(),
    val lastSessionId: Int = 0,
    val inBaseDict: Boolean = false,
) {
    /** Effective frequency on the AOSP 0..255 scale for overlay candidate ranking. */
    fun effectiveOverlayFreq(): Int {
        // Confirmed personal words sit cleanly above PROTECTED_WORD_MIN_FREQ (90) so they are
        // protected from autocorrect and rank well against dictionary neighbors.
        return (122 + min(count, 20) * 3).coerceIn(115, 185)
    }

    /** Small bounded frequency boost (+0..+25) for words already in the base dictionary. */
    fun baseDictBoost(): Int {
        if (blocked || count <= 0) return 0
        return min(count * 3, 25)
    }
}

/**
 * Pure JVM-testable, thread-safe in-memory overlay paired with immutable [CompactWordTrie].
 *
 * Keeps the 716k-node base trie read-only while supporting instant personal word lookup,
 * prefix completion, fuzzy typo recovery (`Mybaord` -> `Myboard`), base-word frequency boosts,
 * read-only FlorisBoard User Dictionary entries, and Smartbar word blocking.
 */
class PersonalLexiconOverlay {
    private val lock = Any()

    // Primary personal entries keyed by exact canonical word
    private val entriesByWord = LinkedHashMap<String, PersonalWordEntry>()
    // Case-insensitive lookup for exact/blocked checks
    private val entriesByLower = HashMap<String, ArrayList<PersonalWordEntry>>()
    // Umlaut-stripped index for O(1) exact/umlaut lookup and fast prefix/fuzzy scans
    private val confirmedByStripped = HashMap<String, ArrayList<PersonalWordEntry>>()
    // Lowercase set of explicitly blocked words
    private val blockedLower = HashSet<String>()
    // Read-only overlay imported from FlorisBoard's existing System/Internal User Dictionary
    private val externalUserWordsByStripped = HashMap<String, ArrayList<PersonalWordEntry>>()
    private val externalUserWordsByWord = HashMap<String, PersonalWordEntry>()

    @Volatile
    private var changeVersion: Long = 0L

    val version: Long get() = changeVersion

    fun loadEntries(entries: Collection<PersonalWordEntry>) = synchronized(lock) {
        entriesByWord.clear()
        for (e in entries) {
            if (isValidWordShape(e.word) || e.blocked) {
                entriesByWord[e.word] = e
            }
        }
        rebuildIndexesLocked()
    }

    fun setExternalUserDictionaryWords(words: Collection<Pair<String, Int>>) = synchronized(lock) {
        externalUserWordsByStripped.clear()
        externalUserWordsByWord.clear()
        for ((rawWord, freq) in words) {
            val w = rawWord.trim()
            if (!isValidWordShape(w)) continue
            val stripped = GermanFolding.stripUmlauts(w)
            val entry = PersonalWordEntry(
                word = w,
                stripped = stripped,
                count = max(1, (freq - 100) / 5),
                confirmed = true,
                blocked = false,
                lastUsedMs = 0L,
                inBaseDict = false,
            )
            externalUserWordsByWord[w] = entry
            externalUserWordsByStripped.getOrPut(stripped) { ArrayList(1) }.add(entry)
        }
        changeVersion++
    }

    private fun rebuildIndexesLocked() {
        entriesByLower.clear()
        confirmedByStripped.clear()
        blockedLower.clear()
        for (e in entriesByWord.values) {
            val lower = e.word.lowercase(Locale.ROOT)
            entriesByLower.getOrPut(lower) { ArrayList(1) }.add(e)
            if (e.blocked) {
                blockedLower.add(lower)
            } else if (e.confirmed && !e.inBaseDict) {
                confirmedByStripped.getOrPut(e.stripped) { ArrayList(1) }.add(e)
            }
        }
        for (list in confirmedByStripped.values) {
            list.sortByDescending { it.count }
        }
        changeVersion++
    }

    fun isBlocked(word: String): Boolean = synchronized(lock) {
        if (blockedLower.isEmpty()) return false
        return word.lowercase(Locale.ROOT) in blockedLower
    }

    /**
     * True if [word] (exact, TitleCase, or ALL CAPS) is a confirmed personal or user-dictionary word.
     */
    fun isConfirmedPersonalWord(word: String): Boolean = synchronized(lock) {
        if (word.isEmpty()) return false
        val stripped = GermanFolding.stripUmlauts(word)
        if (isBlockedLocked(word)) return false
        if (matchesEntryList(word, confirmedByStripped[stripped])) return true
        if (matchesEntryList(word, externalUserWordsByStripped[stripped])) return true
        return false
    }

    private fun isBlockedLocked(word: String): Boolean {
        return blockedLower.isNotEmpty() && word.lowercase(Locale.ROOT) in blockedLower
    }

    private fun matchesEntryList(word: String, list: List<PersonalWordEntry>?): Boolean {
        if (list.isNullOrEmpty()) return false
        val isTitleOrUpper = word[0].isUpperCase() && (
            word.length == 1 ||
                word.substring(1).all { !it.isLetter() || it.isLowerCase() } ||
                word.all { !it.isLetter() || it.isUpperCase() }
            )
        val lower = if (isTitleOrUpper) word.lowercase(Locale.ROOT) else null
        for (e in list) {
            if (e.word == word) return true
            if (lower != null && e.word == lower) return true
        }
        return false
    }

    /**
     * Returns bounded frequency boost (+0..+25) for a word already in the base dictionary.
     */
    fun baseDictBoostFor(word: String): Int = synchronized(lock) {
        val exact = entriesByWord[word]
        if (exact != null && !exact.blocked) return exact.baseDictBoost()
        val lowerList = entriesByLower[word.lowercase(Locale.ROOT)] ?: return 0
        var best = 0
        for (e in lowerList) {
            if (!e.blocked) {
                val b = e.baseDictBoost()
                if (b > best) best = b
            }
        }
        return best
    }

    /**
     * Returns all active (confirmed personal + read-only user dictionary) entries sharing [strippedKey].
     */
    fun lookupByStripped(strippedKey: String): List<PersonalWordEntry> = synchronized(lock) {
        val a = confirmedByStripped[strippedKey]
        val b = externalUserWordsByStripped[strippedKey]
        if (a.isNullOrEmpty() && b.isNullOrEmpty()) return emptyList()
        val out = ArrayList<PersonalWordEntry>((a?.size ?: 0) + (b?.size ?: 0))
        val seen = HashSet<String>()
        if (a != null) {
            for (e in a) {
                if (!isBlockedLocked(e.word) && seen.add(e.word)) out.add(e)
            }
        }
        if (b != null) {
            for (e in b) {
                if (!isBlockedLocked(e.word) && seen.add(e.word)) out.add(e)
            }
        }
        return out
    }

    /**
     * Returns up to [maxResults] active personal/user-dictionary words extending [strippedPrefix].
     */
    fun collectPrefixes(strippedPrefix: String, maxResults: Int = 8): List<PersonalWordEntry> = synchronized(lock) {
        if (strippedPrefix.length < 2 || maxResults <= 0) return emptyList()
        val out = ArrayList<PersonalWordEntry>(maxResults)
        val seen = HashSet<String>()

        fun scanMap(map: Map<String, ArrayList<PersonalWordEntry>>) {
            for ((sk, list) in map) {
                if (sk.length > strippedPrefix.length && sk.startsWith(strippedPrefix)) {
                    for (e in list) {
                        if (!isBlockedLocked(e.word) && seen.add(e.word)) {
                            out.add(e)
                        }
                    }
                }
            }
        }
        scanMap(confirmedByStripped)
        scanMap(externalUserWordsByStripped)
        if (out.isEmpty()) return emptyList()
        out.sortByDescending { it.effectiveOverlayFreq() }
        return if (out.size > maxResults) out.subList(0, maxResults) else out
    }

    /**
     * Fast keyboard-proximity fuzzy match over active personal & user-dictionary words.
     */
    fun searchFuzzy(
        lower: String,
        stripped: String,
        layout: KeyProximity.Layout,
        maxBudget: Double,
        maxResults: Int = 6,
        touchTrace: WordTouchTrace? = null,
    ): List<Pair<PersonalWordEntry, Double>> = synchronized(lock) {
        if (stripped.length < 2) return emptyList()
        val results = ArrayList<Pair<PersonalWordEntry, Double>>(maxResults)
        val seen = HashSet<String>()
        val maxLenDiff = if (maxBudget >= 1.30) 2 else 1

        fun scanMap(map: Map<String, ArrayList<PersonalWordEntry>>) {
            for ((sk, list) in map) {
                if (abs(sk.length - stripped.length) > maxLenDiff) continue
                // Quick stripped distance pre-check
                val approx = KeyProximity.weightedDamerauLevenshtein(stripped, sk, layout, maxBudget, touchTrace)
                if (approx.isInfinite()) continue
                for (e in list) {
                    if (isBlockedLocked(e.word) || !seen.add(e.word)) continue
                    val exact = KeyProximity.weightedDamerauLevenshtein(
                        a = lower,
                        b = e.word.lowercase(Locale.ROOT),
                        layout = layout,
                        maxCost = maxBudget + 0.35,
                        touchTrace = touchTrace,
                    )
                    if (!exact.isInfinite()) {
                        results.add(e to exact)
                    }
                }
            }
        }

        scanMap(confirmedByStripped)
        scanMap(externalUserWordsByStripped)
        if (results.isEmpty()) return emptyList()
        results.sortWith(compareBy<Pair<PersonalWordEntry, Double>> { it.second }.thenByDescending { it.first.count })
        return if (results.size > maxResults) results.subList(0, maxResults) else results
    }

    /**
     * Explicit `[word] (keep)` tap: immediately confirms an unknown personal word so it is
     * permanently protected and suggested across future sessions. Already-known base dictionary
     * words are NOT added to the personal word list (avoiding clutter).
     */
    fun recordExplicitKeep(
        word: String,
        alreadyInBaseDict: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        sessionId: Int = 0,
    ): PersonalWordEntry? = synchronized(lock) {
        val clean = word.trim()
        if (alreadyInBaseDict || !isValidWordShape(clean)) return null
        val prev = entriesByWord[clean]
        val updated = PersonalWordEntry(
            word = clean,
            stripped = GermanFolding.stripUmlauts(clean),
            count = max((prev?.count ?: 0) + 1, PROMOTION_THRESHOLD),
            confirmed = true,
            blocked = false,
            lastUsedMs = nowMs,
            lastSessionId = sessionId,
            inBaseDict = false,
        )
        entriesByWord[clean] = updated
        pruneIfNeededLocked()
        rebuildIndexesLocked()
        return updated
    }

    /**
     * Implicit word commit (Space / punctuation):
     * - For unknown words: stages at `count = 1` (`confirmed = false`) on first use; promotes to
     *   `confirmed = true` once typed deliberately in >= [PROMOTION_THRESHOLD] distinct sessions.
     * - For known base-dictionary words: gently tracks usage count for small personal frequency boost.
     */
    fun recordWordCommitted(
        word: String,
        alreadyInBaseDict: Boolean,
        sessionId: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): PersonalWordEntry? = synchronized(lock) {
        val clean = word.trim()
        if (!isValidWordShape(clean)) return null
        val prev = entriesByWord[clean]
        if (prev?.blocked == true) return null

        val updated = if (alreadyInBaseDict) {
            val nextCount = min((prev?.count ?: 0) + 1, MAX_BASE_BOOST_COUNT)
            PersonalWordEntry(
                word = clean,
                stripped = GermanFolding.stripUmlauts(clean),
                count = nextCount,
                confirmed = false,
                blocked = false,
                lastUsedMs = nowMs,
                lastSessionId = sessionId,
                inBaseDict = true,
            )
        } else {
            // Require distinct sessions before promoting an implicitly typed OOV word to avoid learning typos
            val isNewSession = prev == null || prev.lastSessionId != sessionId
            val nextCount = when {
                prev == null -> 1
                prev.confirmed -> min(prev.count + 1, 999)
                isNewSession -> prev.count + 1
                else -> prev.count
            }
            val nowConfirmed = (prev?.confirmed == true) || nextCount >= PROMOTION_THRESHOLD
            PersonalWordEntry(
                word = clean,
                stripped = GermanFolding.stripUmlauts(clean),
                count = nextCount,
                confirmed = nowConfirmed,
                blocked = false,
                lastUsedMs = nowMs,
                lastSessionId = sessionId,
                inBaseDict = false,
            )
        }
        entriesByWord[clean] = updated
        pruneIfNeededLocked()
        rebuildIndexesLocked()
        return updated
    }

    /**
     * Immediate 1-step Backspace revert of an auto-commit: counts as one deliberate strike
     * for [originalWord] (if unknown), so confirming it in a future session promotes it.
     */
    fun recordAutoCommitReverted(
        originalWord: String,
        alreadyInBaseDict: Boolean,
        sessionId: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): PersonalWordEntry? {
        if (alreadyInBaseDict) return null
        return recordWordCommitted(
            word = originalWord,
            alreadyInBaseDict = false,
            sessionId = sessionId,
            nowMs = nowMs,
        )
    }

    fun addManualWord(word: String, nowMs: Long = System.currentTimeMillis()): PersonalWordEntry? = synchronized(lock) {
        val clean = word.trim()
        if (!isValidWordShape(clean)) return null
        val prev = entriesByWord[clean]
        val updated = PersonalWordEntry(
            word = clean,
            stripped = GermanFolding.stripUmlauts(clean),
            count = max(prev?.count ?: 0, PROMOTION_THRESHOLD),
            confirmed = true,
            blocked = false,
            lastUsedMs = nowMs,
            lastSessionId = prev?.lastSessionId ?: 0,
            inBaseDict = false,
        )
        entriesByWord[clean] = updated
        pruneIfNeededLocked()
        rebuildIndexesLocked()
        return updated
    }

    fun deleteWord(word: String): Boolean = synchronized(lock) {
        val removed = entriesByWord.remove(word) != null
        if (removed) rebuildIndexesLocked()
        return removed
    }

    fun blockWord(word: String, nowMs: Long = System.currentTimeMillis()): PersonalWordEntry? = synchronized(lock) {
        val clean = word.trim()
        if (clean.isEmpty() || clean.length > MAX_WORD_LEN) return null
        val updated = PersonalWordEntry(
            word = clean,
            stripped = GermanFolding.stripUmlauts(clean),
            count = 0,
            confirmed = false,
            blocked = true,
            lastUsedMs = nowMs,
            lastSessionId = 0,
            inBaseDict = false,
        )
        entriesByWord[clean] = updated
        rebuildIndexesLocked()
        return updated
    }

    fun unblockWord(word: String): Boolean = synchronized(lock) {
        val prev = entriesByWord[word] ?: return false
        if (!prev.blocked) return false
        entriesByWord.remove(word)
        rebuildIndexesLocked()
        return true
    }

    fun clearAll() = synchronized(lock) {
        entriesByWord.clear()
        rebuildIndexesLocked()
    }

    fun snapshotConfirmedWords(): List<PersonalWordEntry> = synchronized(lock) {
        entriesByWord.values
            .filter { it.confirmed && !it.blocked && !it.inBaseDict }
            .sortedWith(compareByDescending<PersonalWordEntry> { it.count }.thenBy { it.word.lowercase(Locale.ROOT) })
    }

    fun snapshotBlockedWords(): List<PersonalWordEntry> = synchronized(lock) {
        entriesByWord.values
            .filter { it.blocked }
            .sortedBy { it.word.lowercase(Locale.ROOT) }
    }

    fun snapshotAllPersisted(): List<PersonalWordEntry> = synchronized(lock) {
        entriesByWord.values.toList()
    }

    fun exportTsv(): String = synchronized(lock) {
        val sb = StringBuilder()
        sb.append("# word\tcount\tstatus\n")
        val confirmed = snapshotConfirmedWords()
        for (e in confirmed) {
            sb.append(e.word).append('\t').append(e.count).append("\tlearned\n")
        }
        val blocked = snapshotBlockedWords()
        for (e in blocked) {
            sb.append(e.word).append('\t').append(0).append("\tblocked\n")
        }
        return sb.toString()
    }

    fun importTsv(tsv: String, nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        var imported = 0
        for (rawLine in tsv.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split('\t')
            val word = parts[0].trim()
            if (word.isEmpty()) continue
            val status = parts.getOrNull(2)?.trim()?.lowercase(Locale.ROOT) ?: "learned"
            if (status == "blocked") {
                if (word.length <= MAX_WORD_LEN) {
                    entriesByWord[word] = PersonalWordEntry(
                        word = word,
                        stripped = GermanFolding.stripUmlauts(word),
                        count = 0,
                        confirmed = false,
                        blocked = true,
                        lastUsedMs = nowMs,
                    )
                    imported++
                }
            } else if (isValidWordShape(word)) {
                val cnt = parts.getOrNull(1)?.trim()?.toIntOrNull()?.coerceIn(1, 999) ?: PROMOTION_THRESHOLD
                entriesByWord[word] = PersonalWordEntry(
                    word = word,
                    stripped = GermanFolding.stripUmlauts(word),
                    count = max(cnt, PROMOTION_THRESHOLD),
                    confirmed = true,
                    blocked = false,
                    lastUsedMs = nowMs,
                    inBaseDict = false,
                )
                imported++
            }
        }
        if (imported > 0) {
            pruneIfNeededLocked()
            rebuildIndexesLocked()
        }
        return imported
    }

    private fun pruneIfNeededLocked() {
        val confirmedCount = entriesByWord.values.count { it.confirmed && !it.blocked && !it.inBaseDict }
        if (confirmedCount > MAX_CONFIRMED_ENTRIES) {
            val victims = entriesByWord.values
                .filter { it.confirmed && !it.blocked && !it.inBaseDict }
                .sortedWith(compareBy<PersonalWordEntry> { it.count }.thenBy { it.lastUsedMs })
                .take(confirmedCount - MAX_CONFIRMED_ENTRIES)
            for (v in victims) entriesByWord.remove(v.word)
        }
        val pendingCount = entriesByWord.values.count { !it.confirmed && !it.blocked }
        if (pendingCount > MAX_PENDING_ENTRIES) {
            val victims = entriesByWord.values
                .filter { !it.confirmed && !it.blocked }
                .sortedBy { it.lastUsedMs }
                .take(pendingCount - MAX_PENDING_ENTRIES)
            for (v in victims) entriesByWord.remove(v.word)
        }
    }

    companion object {
        const val PROMOTION_THRESHOLD = 2
        const val MAX_WORD_LEN = 32
        private const val MAX_CONFIRMED_ENTRIES = 5_000
        private const val MAX_PENDING_ENTRIES = 2_000
        private const val MAX_BASE_BOOST_COUNT = 25

        /**
         * Strict word-shape guard so numbers, URLs, emails, paths, codes, and fragments
         * are never learned into the personal dictionary.
         */
        fun isValidWordShape(word: String): Boolean {
            if (word.length !in 2..MAX_WORD_LEN) return false
            if (word.first() == '\'' || word.last() == '\'' || word.first() == '-' || word.last() == '-') {
                return false
            }
            if (word.contains("--") || word.contains("''")) return false
            var letterCount = 0
            var allUpper = true
            for (ch in word) {
                when {
                    ch.isLetter() -> {
                        letterCount++
                        if (!ch.isUpperCase()) allUpper = false
                    }
                    ch == '\'' || ch == '-' -> Unit
                    else -> return false // rejects digits, @, /, _, ., spaces, symbols
                }
            }
            if (letterCount < 2) return false
            // Do not auto-learn ALL-CAPS acronyms/codes (e.g. "QWERT", "IBAN", "HTTPS")
            if (allUpper) return false
            val stripped = GermanFolding.stripUmlauts(word)
            for (ch in stripped) {
                if (CompactWordTrie.charToCode(ch) < 0) return false
            }
            return true
        }
    }
}
