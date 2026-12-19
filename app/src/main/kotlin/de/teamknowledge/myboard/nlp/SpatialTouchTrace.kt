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

import kotlin.math.hypot

/**
 * Snapshot of actual rendered key center coordinates in normalized `[0..1] x [0..1]` keyboard
 * space together with median key dimensions (`keyWidth`, `keyHeight`).
 *
 * Pure JVM-testable (no Android/Compose dependencies).
 */
class SpatialKeyGeometry(
    private val keyCentersX: FloatArray,
    private val keyCentersY: FloatArray,
    private val keyPresent: BooleanArray,
    val keyWidth: Float,
    val keyHeight: Float,
) {
    /**
     * Key-width-normalized Euclidean distance from normalized tap `(tapX, tapY)` to the center
     * of [candChar], or `Float.MAX_VALUE` if [candChar] is not mapped in this geometry.
     */
    fun keyUnitsDistance(tapX: Float, tapY: Float, candChar: Char): Float {
        val idx = charIndex(candChar)
        if (idx < 0 || !keyPresent[idx]) return Float.MAX_VALUE
        val dx = (tapX - keyCentersX[idx]) / keyWidth
        val dy = (tapY - keyCentersY[idx]) / keyHeight
        return hypot(dx, dy)
    }

    /**
     * Smooth spatial substitution cost in `[0.0, 1.0]` calibrated to match [KeyProximity] at
     * `distance == 1.0` (`0.45`), while strongly rewarding borderline edge taps (`<= 0.55` -> `0.15`)
     * and penalizing opposite-edge neighbors (`1.45` -> `0.72`).
     */
    fun substitutionCost(
        typedChar: Char,
        candChar: Char,
        tapX: Float,
        tapY: Float,
        fallbackLayout: KeyProximity.Layout,
    ): Double {
        val la = typedChar.lowercaseChar()
        val lb = candChar.lowercaseChar()
        if (la == lb) return 0.0
        if (KeyProximity.isUmlautBasePair(la, lb)) return 0.15

        val d = keyUnitsDistance(tapX, tapY, lb)
        if (d == Float.MAX_VALUE) {
            return KeyProximity.substitutionCost(la, lb, fallbackLayout)
        }
        return distanceToCost(d)
    }

    companion object {
        private const val MAP_SIZE = 32 // 0..25 a-z, 26=', 27=-, 28=ä, 29=ö, 30=ü, 31=ß

        internal fun charIndex(ch: Char): Int = when (val lc = ch.lowercaseChar()) {
            in 'a'..'z' -> lc.code - 'a'.code
            '\'' -> 26
            '-' -> 27
            'ä' -> 28
            'ö' -> 29
            'ü' -> 30
            'ß' -> 31
            else -> -1
        }

        internal fun distanceToCost(d: Float): Double = when {
            d <= 0.55f -> 0.15
            d <= 1.00f -> 0.15 + ((d - 0.55f) / 0.45f) * 0.30
            d <= 1.55f -> 0.45 + ((d - 1.00f) / 0.55f) * 0.33
            d <= 2.10f -> 0.78 + ((d - 1.55f) / 0.55f) * 0.22
            else -> 1.00
        }

        /**
         * Builds [SpatialKeyGeometry] from a list of `(char, centerX, centerY, width, height)` key
         * descriptors in normalized `[0..1]` keyboard coordinates.
         */
        fun fromKeyRects(
            keys: List<KeyRectDescriptor>,
        ): SpatialKeyGeometry? {
            if (keys.isEmpty()) return null
            val xs = FloatArray(MAP_SIZE)
            val ys = FloatArray(MAP_SIZE)
            val present = BooleanArray(MAP_SIZE)
            val widths = ArrayList<Float>(keys.size)
            val heights = ArrayList<Float>(keys.size)
            var count = 0
            for (k in keys) {
                val idx = charIndex(k.char)
                if (idx < 0 || k.width <= 0f || k.height <= 0f) continue
                xs[idx] = k.centerX
                ys[idx] = k.centerY
                present[idx] = true
                widths.add(k.width)
                heights.add(k.height)
                count++
            }
            if (count < 10) return null
            widths.sort()
            heights.sort()
            val medianW = widths[widths.size / 2].coerceAtLeast(0.02f)
            val medianH = heights[heights.size / 2].coerceAtLeast(0.05f)
            return SpatialKeyGeometry(
                keyCentersX = xs,
                keyCentersY = ys,
                keyPresent = present,
                keyWidth = medianW,
                keyHeight = medianH,
            )
        }
    }
}

data class KeyRectDescriptor(
    val char: Char,
    val centerX: Float,
    val centerY: Float,
    val width: Float,
    val height: Float,
)

/**
 * Immutable per-word spatial tap trace verified to align 1-for-1 with the active typed word.
 */
class WordTouchTrace(
    private val typedChars: CharArray,
    private val tapXs: FloatArray,
    private val tapYs: FloatArray,
    private val geometry: SpatialKeyGeometry,
) {
    val length: Int get() = typedChars.size

    fun substitutionCost(
        pos: Int,
        candChar: Char,
        fallbackLayout: KeyProximity.Layout,
    ): Double {
        if (pos !in typedChars.indices) return 1.0
        return geometry.substitutionCost(
            typedChar = typedChars[pos],
            candChar = candChar,
            tapX = tapXs[pos],
            tapY = tapYs[pos],
            fallbackLayout = fallbackLayout,
        )
    }
}

/**
 * RAM-only, thread-safe tap trace buffer for the single active composing word.
 *
 * Privacy & alignment invariants:
 * - Never persisted to disk; cleared immediately on Space/punctuation, cursor jump, password,
 *   incognito mode, or keyboard close.
 * - [snapshotForWord] verifies an exact character-by-character match against the active word so
 *   pasted text, voice transcripts, or cursor jumps automatically fall back to discrete [KeyProximity].
 */
class TouchTraceBuffer {
    private val lock = Any()
    private val chars = ArrayList<Char>(24)
    private val xs = ArrayList<Float>(24)
    private val ys = ArrayList<Float>(24)
    private var lastGeometry: SpatialKeyGeometry? = null

    fun recordTap(
        char: Char,
        normX: Float,
        normY: Float,
        geometry: SpatialKeyGeometry?,
        isPrivate: Boolean,
    ) = synchronized(lock) {
        if (isPrivate || geometry == null) {
            clearLocked()
            return@synchronized
        }
        if (!char.isLetter() && char != '\'' && char != '-') {
            clearLocked()
            return@synchronized
        }
        if (chars.size >= MAX_TRACE_LEN) {
            clearLocked()
            return@synchronized
        }
        if (lastGeometry != null && lastGeometry !== geometry) {
            // Layout/orientation changed mid-word; reset to avoid mixing coordinate systems
            clearLocked()
        }
        lastGeometry = geometry
        chars.add(char.lowercaseChar())
        xs.add(normX)
        ys.add(normY)
    }

    fun recordBackspace() = synchronized(lock) {
        if (chars.isNotEmpty()) {
            val last = chars.size - 1
            chars.removeAt(last)
            xs.removeAt(last)
            ys.removeAt(last)
        }
    }

    fun clear() = synchronized(lock) {
        clearLocked()
    }

    private fun clearLocked() {
        chars.clear()
        xs.clear()
        ys.clear()
        lastGeometry = null
    }

    /**
     * Returns an immutable [WordTouchTrace] if and only if the buffered taps match [typedWord]
     * exactly in length and characters; otherwise returns `null` for clean discrete fallback.
     */
    fun snapshotForWord(typedWord: String): WordTouchTrace? = synchronized(lock) {
        val geom = lastGeometry ?: return null
        if (typedWord.length != chars.size || chars.isEmpty()) return null
        for (i in typedWord.indices) {
            if (typedWord[i].lowercaseChar() != chars[i]) return null
        }
        return WordTouchTrace(
            typedChars = CharArray(chars.size) { chars[it] },
            tapXs = FloatArray(xs.size) { xs[it] },
            tapYs = FloatArray(ys.size) { ys[it] },
            geometry = geom,
        )
    }

    companion object {
        private const val MAX_TRACE_LEN = 32
    }
}
