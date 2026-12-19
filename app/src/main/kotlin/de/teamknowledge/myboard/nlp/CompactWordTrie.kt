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
import java.io.DataInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Compact flat-array prefix trie keyed by umlaut/diacritic-stripped lowercase ASCII
 * (`a-z`, `'`, `-`), holding 250k+ bilingual DE+EN canonical entries in ~12 MB JVM heap.
 *
 * Supports:
 * - O(L) exact / umlaut-folded lookup with zero per-word HashMap overhead
 * - Max-subtree-frequency guided prefix completion (`ubrig` -> `übrigens`, `ha` -> `haben`/`have`)
 * - Full-vocabulary keyboard-proximity weighted best-first fuzzy search (A* / Dijkstra) up to
 *   2+ edits anywhere in the word (including first-two-letter slips like `frklappt` -> `geklappt`)
 */
class CompactWordTrie internal constructor(
    private val utf8Pool: ByteArray,
    private val wordOffsets: IntArray,
    private val deFreqs: ByteArray,
    private val enFreqs: ByteArray,
    private val flags: ByteArray,
    private val nodeFirstChild: IntArray,
    internal val nodeEntryStart: IntArray,
    private val nodeMeta: IntArray,
) {
    val size: Int get() = deFreqs.size
    val nodeCount: Int get() = nodeMeta.size

    fun wordAt(entryIdx: Int): String {
        val start = wordOffsets[entryIdx]
        val end = wordOffsets[entryIdx + 1]
        return String(utf8Pool, start, end - start, StandardCharsets.UTF_8)
    }

    fun deFreqAt(entryIdx: Int): Int = deFreqs[entryIdx].toInt() and 0xFF

    fun enFreqAt(entryIdx: Int): Int = enFreqs[entryIdx].toInt() and 0xFF

    fun maxFreqAt(entryIdx: Int): Int = max(deFreqAt(entryIdx), enFreqAt(entryIdx))

    fun isOffensiveAt(entryIdx: Int): Boolean = (flags[entryIdx].toInt() and 1) != 0

    fun toEntry(entryIdx: Int): BilingualDictionaryEngine.Entry {
        return BilingualDictionaryEngine.Entry(
            canonical = wordAt(entryIdx),
            deFreq = deFreqAt(entryIdx),
            enFreq = enFreqAt(entryIdx),
            isOffensive = isOffensiveAt(entryIdx),
        )
    }

    fun allWords(): List<String> {
        val out = ArrayList<String>(size)
        for (i in 0 until size) {
            out.add(wordAt(i))
        }
        return out
    }

    private fun charCodeOf(nodeIdx: Int): Int = nodeMeta[nodeIdx] and 0x3F
    private fun childCountOf(nodeIdx: Int): Int = (nodeMeta[nodeIdx] ushr 6) and 0x3F
    internal fun entryCountOf(nodeIdx: Int): Int = (nodeMeta[nodeIdx] ushr 12) and 0xFF
    private fun maxSubtreeFreqOf(nodeIdx: Int): Int = (nodeMeta[nodeIdx] ushr 20) and 0xFF

    /**
     * Finds the child of [nodeIdx] labeled with [code], or `-1` if absent.
     * Children are stored contiguously in ascending `charCode` order.
     */
    internal fun findChild(nodeIdx: Int, code: Int): Int {
        val count = childCountOf(nodeIdx)
        if (count == 0) return -1
        val first = nodeFirstChild[nodeIdx]
        if (count <= 6) {
            for (i in first until first + count) {
                val c = charCodeOf(i)
                if (c == code) return i
                if (c > code) return -1
            }
            return -1
        }
        var lo = first
        var hi = first + count - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = charCodeOf(mid)
            when {
                c < code -> lo = mid + 1
                c > code -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    /**
     * Walks the trie along [strippedKey] (already umlaut-stripped lowercase) and returns the
     * matching node index, or `-1` if absent.
     */
    fun findNode(strippedKey: String): Int {
        if (nodeCount == 0 || strippedKey.isEmpty()) return -1
        var node = 0
        for (i in 0 until strippedKey.length) {
            val code = charToCode(strippedKey[i])
            if (code < 0) return -1
            node = findChild(node, code)
            if (node < 0) return -1
        }
        return node
    }

    internal inline fun forEachEntryAtNode(nodeIdx: Int, action: (entryIdx: Int) -> Unit) {
        if (nodeIdx < 0) return
        val start = nodeEntryStart[nodeIdx]
        if (start < 0) return
        val count = entryCountOf(nodeIdx)
        for (i in start until start + count) {
            action(i)
        }
    }

    /**
     * Collects up to [maxResults] highest-frequency prefix completions strictly extending
     * [strippedPrefix], guided in O(k log k) by per-node `maxSubtreeFreq`.
     */
    fun collectTopPrefixes(
        strippedPrefix: String,
        maxResults: Int,
        allowPossiblyOffensive: Boolean,
        onEntry: (entryIdx: Int) -> Unit,
    ) {
        val startNode = findNode(strippedPrefix)
        if (startNode < 0 || maxResults <= 0) return
        val startChildren = childCountOf(startNode)
        if (startChildren == 0) return

        // Max-heap of nodes ordered by (maxSubtreeFreq, -depth)
        val heap = IntMaxHeap(64)
        val first = nodeFirstChild[startNode]
        for (c in first until first + startChildren) {
            heap.push(c, maxSubtreeFreqOf(c))
        }

        // Collect slightly more than maxResults so final frequency sort is exact
        val targetCollect = maxResults * 2
        val collected = IntArray(targetCollect)
        var collectedCount = 0
        var pops = 0
        val maxPops = max(256, maxResults * 32)

        while (!heap.isEmpty() && pops < maxPops && collectedCount < targetCollect) {
            val node = heap.popNode()
            pops++
            val eStart = nodeEntryStart[node]
            if (eStart >= 0) {
                val eCnt = entryCountOf(node)
                for (i in eStart until eStart + eCnt) {
                    if (allowPossiblyOffensive || !isOffensiveAt(i)) {
                        if (collectedCount < targetCollect) {
                            collected[collectedCount++] = i
                        }
                    }
                }
            }
            val cc = childCountOf(node)
            if (cc > 0) {
                val fc = nodeFirstChild[node]
                for (child in fc until fc + cc) {
                    heap.push(child, maxSubtreeFreqOf(child))
                }
            }
        }

        if (collectedCount == 0) return
        // Insertion sort collected entry indices by descending maxFreq (small array <= 32)
        for (i in 1 until collectedCount) {
            val key = collected[i]
            val keyFreq = maxFreqAt(key)
            var j = i - 1
            while (j >= 0 && maxFreqAt(collected[j]) < keyFreq) {
                collected[j + 1] = collected[j]
                j--
            }
            collected[j + 1] = key
        }

        val emitCount = min(collectedCount, maxResults)
        for (i in 0 until emitCount) {
            onEntry(collected[i])
        }
    }

    /**
     * Full-vocabulary keyboard-proximity weighted best-first fuzzy search over [strippedQuery].
     *
     * Explores substitutions (weighted by QWERTZ/QWERTY key distance), adjacent transpositions,
     * deletions, and insertions across the entire trie up to [maxBudget] cost and [maxExpansions]
     * state pops. Uses a small progress tie-breaker so matching tails advance straight to leaves.
     */
    fun searchFuzzy(
        strippedQuery: String,
        layout: KeyProximity.Layout,
        maxBudget: Double,
        maxExpansions: Int = DEFAULT_MAX_EXPANSIONS,
        minEffectiveCutoffWhenExactFound: Double = 0.70,
        touchTrace: WordTouchTrace? = null,
        onTerminalNode: (nodeIdx: Int, strippedEditCost: Double) -> Unit,
    ) {
        if (nodeCount == 0 || strippedQuery.isEmpty()) return
        val qLen = strippedQuery.length
        if (qLen > MAX_QUERY_LEN) return

        val activeTrace = if (touchTrace != null && touchTrace.length == qLen) touchTrace else null
        // Precompute query char codes and substitution cost table [qLen][ALPHABET_SIZE] in milli-units
        val qCodes = IntArray(qLen) { charToCode(strippedQuery[it]) }
        val subCostsMilli = Array(qLen) { pos ->
            val qCh = strippedQuery[pos]
            IntArray(ALPHABET_SIZE) { code ->
                val cCh = CODE_TO_CHAR[code]
                if (cCh == qCh) 0
                else {
                    val cost = activeTrace?.substitutionCost(pos, cCh, layout)
                        ?: KeyProximity.substitutionCost(qCh, cCh, layout)
                    (cost * COST_SCALE).roundToInt()
                }
            }
        }

        val maxBudgetMilli = (maxBudget * COST_SCALE).roundToInt()
        val insDelMilli = (KeyProximity.INSERT_DELETE_COST * COST_SCALE).roundToInt()
        val aposInsMilli = (KeyProximity.APOSTROPHE_INSERT_COST * COST_SCALE).roundToInt()
        val transMilli = (KeyProximity.TRANSPOSITION_COST * COST_SCALE).roundToInt()
        val minExactCutoffMilli = (minEffectiveCutoffWhenExactFound * COST_SCALE).roundToInt()

        var effectiveCutoffMilli = maxBudgetMilli
        var bestHitCostMilli = Int.MAX_VALUE
        var distinctTerminalHits = 0

        val heap = FuzzyMinHeap(256)
        val bestStateCost = LongIntTable(2048)

        fun tryPush(nodeIdx: Int, pos: Int, costMilli: Int, lastOp: Int) {
            if (costMilli > effectiveCutoffMilli) return
            val stateKey = (nodeIdx.toLong() shl 6) or pos.toLong()
            val prev = bestStateCost.getOrMax(stateKey)
            if (costMilli >= prev) return
            bestStateCost.put(stateKey, costMilli)
            // Priority: costMilli minus a small per-char progress bonus so matching tails finish immediately
            // while still preserving ordering across different edit-cost tiers.
            val freqHint = maxSubtreeFreqOf(nodeIdx)
            val priority = costMilli - pos * PROGRESS_BONUS_MILLI - (freqHint ushr 5)
            heap.push(priority, nodeIdx, pos, costMilli, lastOp)
        }

        tryPush(nodeIdx = 0, pos = 0, costMilli = 0, lastOp = OP_NORMAL)

        var expansions = 0
        while (!heap.isEmpty() && expansions < maxExpansions) {
            val nodeIdx = heap.popNode()
            val pos = heap.lastPoppedPos
            val costMilli = heap.lastPoppedCost
            val lastOp = heap.lastPoppedOp
            if (costMilli > effectiveCutoffMilli) continue

            // Skip stale heap entries superseded by a cheaper path to (nodeIdx, pos)
            val stateKey = (nodeIdx.toLong() shl 6) or pos.toLong()
            if (costMilli > bestStateCost.getOrMax(stateKey)) continue

            expansions++

            // If we have consumed the entire query, emit terminal entries at this node
            if (pos == qLen) {
                if (nodeEntryStart[nodeIdx] >= 0) {
                    onTerminalNode(nodeIdx, costMilli / COST_SCALE.toDouble())
                    distinctTerminalHits++
                    if (costMilli < bestHitCostMilli) {
                        bestHitCostMilli = costMilli
                    }
                    // Dynamically tighten search budget once we have solid low-cost hits
                    if (distinctTerminalHits >= 4 && bestHitCostMilli <= 200) {
                        effectiveCutoffMilli = min(effectiveCutoffMilli, max(bestHitCostMilli + 550, minExactCutoffMilli))
                    } else if (distinctTerminalHits >= 6 && bestHitCostMilli <= 550) {
                        effectiveCutoffMilli = min(effectiveCutoffMilli, bestHitCostMilli + 480)
                    } else if (distinctTerminalHits >= 8) {
                        effectiveCutoffMilli = min(effectiveCutoffMilli, bestHitCostMilli + 350)
                    }
                }
                // Still allow trailing insertions (user missed a trailing letter like `Badehos` -> `Badehose`)
                val cc = childCountOf(nodeIdx)
                if (cc > 0 && lastOp != OP_DEL) {
                    val fc = nodeFirstChild[nodeIdx]
                    for (child in fc until fc + cc) {
                        val cCode = charCodeOf(child)
                        val insCost = if (cCode == CODE_APOSTROPHE) aposInsMilli else insDelMilli
                        val nextCost = costMilli + insCost
                        if (nextCost <= effectiveCutoffMilli) {
                            tryPush(child, pos, nextCost, OP_INS)
                        }
                    }
                }
                continue
            }

            // 1. Deletion: user typed an extra character (skip strippedQuery[pos])
            if (lastOp != OP_INS) {
                val delCost = costMilli + insDelMilli
                if (delCost <= effectiveCutoffMilli) {
                    tryPush(nodeIdx, pos + 1, delCost, OP_DEL)
                }
            }

            val cc = childCountOf(nodeIdx)
            if (cc == 0) continue
            val fc = nodeFirstChild[nodeIdx]
            val qCode = qCodes[pos]
            val subRow = subCostsMilli[pos]

            // 2. Adjacent transposition: swap strippedQuery[pos] and strippedQuery[pos + 1]
            if (pos + 1 < qLen) {
                val nextQCode = qCodes[pos + 1]
                if (qCode >= 0 && nextQCode >= 0 && qCode != nextQCode) {
                    val transCost = costMilli + transMilli
                    if (transCost <= effectiveCutoffMilli) {
                        val c1 = findChild(nodeIdx, nextQCode)
                        if (c1 >= 0) {
                            val c2 = findChild(c1, qCode)
                            if (c2 >= 0) {
                                tryPush(c2, pos + 2, transCost, OP_NORMAL)
                            }
                        }
                    }
                }
            }

            // 3. Match, Substitution, and Insertion over children
            for (child in fc until fc + cc) {
                val cCode = charCodeOf(child)
                if (cCode >= ALPHABET_SIZE) continue

                // 3a. Match or substitution
                val subCost = costMilli + subRow[cCode]
                if (subCost <= effectiveCutoffMilli) {
                    tryPush(child, pos + 1, subCost, OP_NORMAL)
                }

                // 3b. Insertion: user missed a character before strippedQuery[pos]
                if (lastOp != OP_DEL) {
                    val insCost = costMilli + if (cCode == CODE_APOSTROPHE) aposInsMilli else insDelMilli
                    if (insCost <= effectiveCutoffMilli) {
                        tryPush(child, pos, insCost, OP_INS)
                    }
                }
            }
        }
    }

    /** Compact primitive max-heap for top-frequency prefix traversal. */
    private class IntMaxHeap(initialCap: Int) {
        private var nodes = IntArray(initialCap)
        private var priorities = IntArray(initialCap)
        private var size = 0

        fun isEmpty(): Boolean = size == 0

        fun push(node: Int, priority: Int) {
            if (size == nodes.size) {
                nodes = nodes.copyOf(size * 2)
                priorities = priorities.copyOf(size * 2)
            }
            var i = size++
            while (i > 0) {
                val parent = (i - 1) ushr 1
                if (priorities[parent] >= priority) break
                nodes[i] = nodes[parent]
                priorities[i] = priorities[parent]
                i = parent
            }
            nodes[i] = node
            priorities[i] = priority
        }

        fun popNode(): Int {
            val top = nodes[0]
            val lastNode = nodes[--size]
            val lastPrio = priorities[size]
            if (size > 0) {
                var i = 0
                val half = size ushr 1
                while (i < half) {
                    var child = (i shl 1) + 1
                    val right = child + 1
                    if (right < size && priorities[right] > priorities[child]) {
                        child = right
                    }
                    if (lastPrio >= priorities[child]) break
                    nodes[i] = nodes[child]
                    priorities[i] = priorities[child]
                    i = child
                }
                nodes[i] = lastNode
                priorities[i] = lastPrio
            }
            return top
        }
    }

    /** Compact primitive min-heap for fuzzy best-first search (zero object allocation per state). */
    private class FuzzyMinHeap(initialCap: Int) {
        private var prios = IntArray(initialCap)
        private var nodes = IntArray(initialCap)
        // Packed: pos (6 bits) | lastOp (2 bits) | costMilli (24 bits)
        private var metas = IntArray(initialCap)
        private var size = 0

        var lastPoppedPos: Int = 0
            private set
        var lastPoppedCost: Int = 0
            private set
        var lastPoppedOp: Int = 0
            private set

        fun isEmpty(): Boolean = size == 0

        fun push(priority: Int, node: Int, pos: Int, costMilli: Int, lastOp: Int) {
            if (size == prios.size) {
                val nextCap = size * 2
                prios = prios.copyOf(nextCap)
                nodes = nodes.copyOf(nextCap)
                metas = metas.copyOf(nextCap)
            }
            val meta = (pos and 0x3F) or ((lastOp and 0x3) shl 6) or (costMilli shl 8)
            var i = size++
            while (i > 0) {
                val parent = (i - 1) ushr 1
                if (prios[parent] <= priority) break
                prios[i] = prios[parent]
                nodes[i] = nodes[parent]
                metas[i] = metas[parent]
                i = parent
            }
            prios[i] = priority
            nodes[i] = node
            metas[i] = meta
        }

        fun popNode(): Int {
            val topNode = nodes[0]
            val topMeta = metas[0]
            lastPoppedPos = topMeta and 0x3F
            lastPoppedOp = (topMeta ushr 6) and 0x3
            lastPoppedCost = topMeta ushr 8

            val lastPrio = prios[--size]
            val lastNode = nodes[size]
            val lastMeta = metas[size]
            if (size > 0) {
                var i = 0
                val half = size ushr 1
                while (i < half) {
                    var child = (i shl 1) + 1
                    val right = child + 1
                    if (right < size && prios[right] < prios[child]) {
                        child = right
                    }
                    if (lastPrio <= prios[child]) break
                    prios[i] = prios[child]
                    nodes[i] = nodes[child]
                    metas[i] = metas[child]
                    i = child
                }
                prios[i] = lastPrio
                nodes[i] = lastNode
                metas[i] = lastMeta
            }
            return topNode
        }
    }

    /** Primitive open-addressing Long -> Int table for state deduplication without Long boxing. */
    private class LongIntTable(initialCap: Int) {
        private var keys: LongArray
        private var vals: IntArray
        private var mask: Int
        private var count = 0
        private var threshold: Int

        init {
            var cap = 16
            while (cap < initialCap) cap = cap shl 1
            keys = LongArray(cap) { EMPTY_KEY }
            vals = IntArray(cap)
            mask = cap - 1
            threshold = (cap * 3) ushr 2
        }

        fun getOrMax(key: Long): Int {
            var idx = mix(key) and mask
            while (true) {
                val k = keys[idx]
                if (k == EMPTY_KEY) return Int.MAX_VALUE
                if (k == key) return vals[idx]
                idx = (idx + 1) and mask
            }
        }

        fun put(key: Long, value: Int) {
            if (count >= threshold) rehash()
            var idx = mix(key) and mask
            while (true) {
                val k = keys[idx]
                if (k == EMPTY_KEY) {
                    keys[idx] = key
                    vals[idx] = value
                    count++
                    return
                }
                if (k == key) {
                    vals[idx] = value
                    return
                }
                idx = (idx + 1) and mask
            }
        }

        private fun rehash() {
            val oldKeys = keys
            val oldVals = vals
            val newCap = oldKeys.size shl 1
            keys = LongArray(newCap) { EMPTY_KEY }
            vals = IntArray(newCap)
            mask = newCap - 1
            threshold = (newCap * 3) ushr 2
            count = 0
            for (i in oldKeys.indices) {
                val k = oldKeys[i]
                if (k != EMPTY_KEY) {
                    put(k, oldVals[i])
                }
            }
        }

        companion object {
            private const val EMPTY_KEY = -1L
            private fun mix(k: Long): Int {
                var x = k xor (k ushr 33)
                x *= -0xae502812aa7333L
                x = x xor (x ushr 33)
                return x.toInt()
            }
        }
    }

    companion object {
        private const val MAGIC_MBT1 = 0x4D425431
        private const val ALPHABET_SIZE = 28
        private const val CODE_APOSTROPHE = 26
        private const val CODE_HYPHEN = 27
        private const val MAX_QUERY_LEN = 32
        private const val COST_SCALE = 1000
        private const val PROGRESS_BONUS_MILLI = 18
        private const val OP_NORMAL = 0
        private const val OP_INS = 1
        private const val OP_DEL = 2
        const val DEFAULT_MAX_EXPANSIONS = 4200

        private val CODE_TO_CHAR = CharArray(ALPHABET_SIZE) { i ->
            when {
                i < 26 -> ('a'.code + i).toChar()
                i == CODE_APOSTROPHE -> '\''
                else -> '-'
            }
        }

        internal fun charToCode(ch: Char): Int = when {
            ch in 'a'..'z' -> ch.code - 'a'.code
            ch == '\'' -> CODE_APOSTROPHE
            ch == '-' -> CODE_HYPHEN
            else -> -1
        }

        /**
         * Loads a precompiled MBT1 binary trie stream (plain or gzipped) in ~25-50 ms.
         */
        fun fromBinaryStream(stream: InputStream): CompactWordTrie {
            val buffered = if (stream.markSupported()) stream else BufferedInputStream(stream, 16_384)
            buffered.mark(2)
            val b0 = buffered.read()
            val b1 = buffered.read()
            buffered.reset()
            val isGzip = (b0 == 0x1f && b1 == 0x8b)
            val rawStream = if (isGzip) BufferedInputStream(GZIPInputStream(buffered, 16_384), 16_384) else buffered

            return DataInputStream(rawStream).use { dis ->
                val magic = dis.readInt()
                require(magic == MAGIC_MBT1) { "Invalid MBT1 binary trie magic: 0x${magic.toString(16)}" }
                val entryCount = dis.readInt()
                val nodeCount = dis.readInt()
                val utf8PoolSize = dis.readInt()

                val utf8Pool = ByteArray(utf8PoolSize)
                dis.readFully(utf8Pool)

                val wordLens = ByteArray(entryCount)
                dis.readFully(wordLens)
                val wordOffsets = IntArray(entryCount + 1)
                var off = 0
                for (i in 0 until entryCount) {
                    wordOffsets[i] = off
                    off += (wordLens[i].toInt() and 0xFF)
                }
                wordOffsets[entryCount] = off

                val deFreqs = ByteArray(entryCount)
                dis.readFully(deFreqs)
                val enFreqs = ByteArray(entryCount)
                dis.readFully(enFreqs)
                val flags = ByteArray(entryCount)
                dis.readFully(flags)

                val nodeChar = ByteArray(nodeCount)
                dis.readFully(nodeChar)
                val nodeChildCnt = ByteArray(nodeCount)
                dis.readFully(nodeChildCnt)
                val nodeEntryCnt = ByteArray(nodeCount)
                dis.readFully(nodeEntryCnt)
                val nodeMaxFreq = ByteArray(nodeCount)
                dis.readFully(nodeMaxFreq)

                val nodeFirstChild = IntArray(nodeCount)
                val nodeEntryStart = IntArray(nodeCount)
                val nodeMeta = IntArray(nodeCount)

                var nextChild = 1
                var nextEntry = 0
                for (i in 0 until nodeCount) {
                    val cc = nodeChildCnt[i].toInt() and 0x3F
                    val ec = nodeEntryCnt[i].toInt() and 0xFF
                    if (cc > 0) {
                        nodeFirstChild[i] = nextChild
                        nextChild += cc
                    }
                    if (ec > 0) {
                        nodeEntryStart[i] = nextEntry
                        nextEntry += ec
                    } else {
                        nodeEntryStart[i] = -1
                    }
                    nodeMeta[i] = (nodeChar[i].toInt() and 0x3F) or
                        (cc shl 6) or
                        (ec shl 12) or
                        ((nodeMaxFreq[i].toInt() and 0xFF) shl 20)
                }

                CompactWordTrie(
                    utf8Pool = utf8Pool,
                    wordOffsets = wordOffsets,
                    deFreqs = deFreqs,
                    enFreqs = enFreqs,
                    flags = flags,
                    nodeFirstChild = nodeFirstChild,
                    nodeEntryStart = nodeEntryStart,
                    nodeMeta = nodeMeta,
                )
            }
        }

        /**
         * Builds the identical BFS flat-array [CompactWordTrie] in memory from [entries]
         * (used by `fromTsvLines` in JVM unit tests and TSV fallback loading).
         */
        fun fromEntries(entries: Collection<BilingualDictionaryEngine.Entry>): CompactWordTrie {
            val byStripped = HashMap<String, ArrayList<BilingualDictionaryEngine.Entry>>(entries.size)
            for (entry in entries) {
                val sk = GermanFolding.stripUmlauts(entry.canonical)
                if (sk.isEmpty() || sk.length > MAX_QUERY_LEN) continue
                var valid = true
                for (i in 0 until sk.length) {
                    if (charToCode(sk[i]) < 0) {
                        valid = false
                        break
                    }
                }
                if (!valid) continue
                byStripped.getOrPut(sk) { ArrayList(1) }.add(entry)
            }

            class TempNode {
                var children: IntArray? = null // sparse map via parallel arrays or size-28 array
                var entries: List<BilingualDictionaryEngine.Entry>? = null
                var maxSubtreeFreq: Int = 0
            }

            val tempNodes = ArrayList<TempNode>(max(16, byStripped.size * 2))
            tempNodes.add(TempNode())

            for ((sk, group) in byStripped) {
                group.sortWith(
                    compareByDescending<BilingualDictionaryEngine.Entry> { it.maxFreq }
                        .thenBy { it.canonical }
                )
                val limited = if (group.size > 255) group.subList(0, 255) else group
                val groupMax = limited[0].maxFreq

                var cur = 0
                if (groupMax > tempNodes[0].maxSubtreeFreq) {
                    tempNodes[0].maxSubtreeFreq = groupMax
                }
                for (i in 0 until sk.length) {
                    val code = charToCode(sk[i])
                    val nodeObj = tempNodes[cur]
                    var chArr = nodeObj.children
                    if (chArr == null) {
                        chArr = IntArray(ALPHABET_SIZE) { -1 }
                        nodeObj.children = chArr
                    }
                    var nxt = chArr[code]
                    if (nxt < 0) {
                        nxt = tempNodes.size
                        chArr[code] = nxt
                        val newNode = TempNode()
                        newNode.maxSubtreeFreq = groupMax
                        tempNodes.add(newNode)
                    } else if (groupMax > tempNodes[nxt].maxSubtreeFreq) {
                        tempNodes[nxt].maxSubtreeFreq = groupMax
                    }
                    cur = nxt
                }
                tempNodes[cur].entries = limited
            }

            val nodeCount = tempNodes.size
            val nodeFirstChild = IntArray(nodeCount)
            val nodeEntryStart = IntArray(nodeCount) { -1 }
            val nodeMeta = IntArray(nodeCount)

            val qOld = IntArray(nodeCount)
            val qFlat = IntArray(nodeCount)
            val qCode = IntArray(nodeCount)
            qOld[0] = 0
            qFlat[0] = 0
            qCode[0] = 31

            var totalEntries = 0
            for (n in tempNodes) {
                totalEntries += n.entries?.size ?: 0
            }

            val utf8Out = java.io.ByteArrayOutputStream(max(256, totalEntries * 10))
            val wordOffsets = IntArray(totalEntries + 1)
            val deFreqs = ByteArray(totalEntries)
            val enFreqs = ByteArray(totalEntries)
            val flags = ByteArray(totalEntries)

            var qHead = 0
            var qTail = 1
            var nextFlatId = 1
            var nextEntryIdx = 0

            while (qHead < qTail) {
                val oldId = qOld[qHead]
                val flatId = qFlat[qHead]
                val charCode = qCode[qHead]
                qHead++

                val tn = tempNodes[oldId]
                val chArr = tn.children
                var cc = 0
                val firstChild = nextFlatId
                if (chArr != null) {
                    for (code in 0 until ALPHABET_SIZE) {
                        val childOld = chArr[code]
                        if (childOld >= 0) {
                            qOld[qTail] = childOld
                            qFlat[qTail] = nextFlatId
                            qCode[qTail] = code
                            qTail++
                            nextFlatId++
                            cc++
                        }
                    }
                }
                nodeFirstChild[flatId] = if (cc > 0) firstChild else 0

                val grp = tn.entries
                val ec = grp?.size ?: 0
                if (grp != null && ec > 0) {
                    nodeEntryStart[flatId] = nextEntryIdx
                    for (e in grp) {
                        val bytes = e.canonical.toByteArray(StandardCharsets.UTF_8)
                        wordOffsets[nextEntryIdx] = utf8Out.size()
                        utf8Out.write(bytes)
                        deFreqs[nextEntryIdx] = e.deFreq.coerceIn(0, 255).toByte()
                        enFreqs[nextEntryIdx] = e.enFreq.coerceIn(0, 255).toByte()
                        flags[nextEntryIdx] = if (e.isOffensive) 1 else 0
                        nextEntryIdx++
                    }
                }
                nodeMeta[flatId] = (charCode and 0x3F) or
                    ((cc and 0x3F) shl 6) or
                    ((ec and 0xFF) shl 12) or
                    ((tn.maxSubtreeFreq and 0xFF) shl 20)
            }
            wordOffsets[nextEntryIdx] = utf8Out.size()

            return CompactWordTrie(
                utf8Pool = utf8Out.toByteArray(),
                wordOffsets = wordOffsets,
                deFreqs = deFreqs,
                enFreqs = enFreqs,
                flags = flags,
                nodeFirstChild = nodeFirstChild,
                nodeEntryStart = nodeEntryStart,
                nodeMeta = nodeMeta,
            )
        }
    }
}
