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

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Physical key-proximity model for QWERTZ (default German bilingual layout) and QWERTY.
 *
 * Used to rank single-key slip substitutions (e.g. `e` <-> `r`, `i` <-> `o`) higher than
 * distant substitutions, and to compute weighted Damerau-Levenshtein edit costs.
 */
object KeyProximity {
    enum class Layout {
        QWERTZ,
        QWERTY,
    }

    private data class KeyCoord(val x: Float, val y: Float)

    private val qwertzCoords: Map<Char, KeyCoord> = buildCoordMap(
        rows = listOf(
            0.0f to "qwertzuiopü",
            0.35f to "asdfghjklöä",
            1.0f to "yxcvbnm",
        ),
        extras = mapOf(
            'ß' to KeyCoord(9.8f, 0.2f), // often long-press on s or top-right near p/ü
        ),
    )

    private val qwertyCoords: Map<Char, KeyCoord> = buildCoordMap(
        rows = listOf(
            0.0f to "qwertyuiop",
            0.35f to "asdfghjkl",
            1.0f to "zxcvbnm",
        ),
        extras = mapOf(
            'ä' to KeyCoord(0.35f, 1.0f),
            'ö' to KeyCoord(8.0f, 0.0f),
            'ü' to KeyCoord(6.0f, 0.0f),
            'ß' to KeyCoord(1.35f, 1.0f),
        ),
    )

    private fun buildCoordMap(
        rows: List<Pair<Float, String>>,
        extras: Map<Char, KeyCoord>,
    ): Map<Char, KeyCoord> {
        val map = HashMap<Char, KeyCoord>(40)
        rows.forEachIndexed { rowIdx, (xOffset, chars) ->
            chars.forEachIndexed { colIdx, ch ->
                map[ch] = KeyCoord(xOffset + colIdx.toFloat(), rowIdx.toFloat())
            }
        }
        for ((ch, coord) in extras) {
            map.putIfAbsent(ch, coord)
        }
        return map
    }

    private fun coordsFor(layout: Layout): Map<Char, KeyCoord> = when (layout) {
        Layout.QWERTZ -> qwertzCoords
        Layout.QWERTY -> qwertyCoords
    }

    internal fun isNearSpacebar(char: Char, layout: Layout): Boolean {
        val key = coordsFor(layout)[char.lowercaseChar()] ?: return false
        // The modeled spacebar sits below the middle of the bottom letter row.
        return key.y == 2f && key.x in 3f..7f
    }

    /**
     * Euclidean distance in key-width units between two keys on [layout], or `Float.MAX_VALUE`
     * if either character is not mapped.
     */
    fun distance(a: Char, b: Char, layout: Layout = Layout.QWERTZ): Float {
        val la = a.lowercaseChar()
        val lb = b.lowercaseChar()
        if (la == lb) return 0f
        val map = coordsFor(layout)
        val ca = map[la] ?: return Float.MAX_VALUE
        val cb = map[lb] ?: return Float.MAX_VALUE
        return hypot(ca.x - cb.x, ca.y - cb.y)
    }

    /**
     * Returns normalized substitution cost in `[0.0, 1.0]` for substituting [a] with [b].
     *
     * - Identical char (case-insensitive): `0.0`
     * - Umlaut/eszett base pair (`a`↔`ä`, `o`↔`ö`, `u`↔`ü`, `s`↔`ß`): `0.15`
     * - Directly adjacent key (distance <= 1.2): `0.45`
     * - Nearby diagonal/secondary key (distance <= 1.75): `0.72`
     * - Distant key: `1.0`
     */
    fun substitutionCost(a: Char, b: Char, layout: Layout = Layout.QWERTZ): Double {
        val la = a.lowercaseChar()
        val lb = b.lowercaseChar()
        if (la == lb) return 0.0
        if (isUmlautBasePair(la, lb)) return 0.15
        val dist = distance(la, lb, layout)
        return when {
            dist <= 1.20f -> 0.45
            dist <= 1.75f -> 0.72
            else -> 1.0
        }
    }

    internal fun isUmlautBasePair(a: Char, b: Char): Boolean {
        return (a == 'a' && b == 'ä') || (a == 'ä' && b == 'a') ||
            (a == 'o' && b == 'ö') || (a == 'ö' && b == 'o') ||
            (a == 'u' && b == 'ü') || (a == 'ü' && b == 'u') ||
            (a == 's' && b == 'ß') || (a == 'ß' && b == 's')
    }

    /**
     * Banded weighted Damerau-Levenshtein distance between lowercase [a] and [b].
     * Returns `Double.POSITIVE_INFINITY` if the minimum possible edit cost exceeds [maxCost].
     */
    fun weightedDamerauLevenshtein(
        a: String,
        b: String,
        layout: Layout = Layout.QWERTZ,
        maxCost: Double = 2.0,
        touchTrace: WordTouchTrace? = null,
    ): Double {
        val n = a.length
        val m = b.length
        if (n == 0) return m * INSERT_DELETE_COST
        if (m == 0) return n * INSERT_DELETE_COST
        if (abs(n - m) * INSERT_DELETE_COST > maxCost + 1e-6) {
            return Double.POSITIVE_INFINITY
        }

        val activeTrace = if (touchTrace != null && touchTrace.length == n) touchTrace else null
        val inf = maxCost + 10.0
        var prevPrev = DoubleArray(m + 1) { inf }
        var prev = DoubleArray(m + 1) { j -> j * INSERT_DELETE_COST }
        var curr = DoubleArray(m + 1) { inf }

        for (i in 1..n) {
            curr.fill(inf)
            curr[0] = i * INSERT_DELETE_COST
            var rowMin = curr[0]
            val ai = a[i - 1]
            for (j in 1..m) {
                val bj = b[j - 1]
                val subCost = activeTrace?.substitutionCost(i - 1, bj, layout)
                    ?: substitutionCost(ai, bj, layout)
                var best = prev[j - 1] + subCost
                val del = prev[j] + INSERT_DELETE_COST
                if (del < best) best = del
                val ins = curr[j - 1] + if (bj == '\'') APOSTROPHE_INSERT_COST else INSERT_DELETE_COST
                if (ins < best) best = ins

                if (i > 1 && j > 1 && ai == b[j - 2] && a[i - 2] == bj) {
                    val trans = prevPrev[j - 2] + TRANSPOSITION_COST
                    if (trans < best) best = trans
                }
                curr[j] = best
                if (best < rowMin) rowMin = best
            }
            if (rowMin > maxCost) {
                return Double.POSITIVE_INFINITY
            }
            val tmp = prevPrev
            prevPrev = prev
            prev = curr
            curr = tmp
        }
        val result = prev[m]
        return if (result <= maxCost) result else Double.POSITIVE_INFINITY
    }

    const val INSERT_DELETE_COST = 0.65
    const val TRANSPOSITION_COST = 0.50
    const val APOSTROPHE_INSERT_COST = 0.25
}
