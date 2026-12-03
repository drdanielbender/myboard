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

package de.teamknowledge.myboard.voice.visualizer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Grid configuration for [DotMatrixSineEngine].
 */
data class DotMatrixGridSpec(
    val columns: Int = 77,
    val rows: Int = 13,
) {
    init {
        require(columns >= 9) { "columns must be >= 9" }
        require(rows >= 5) { "rows must be >= 5" }
    }

    companion object {
        /** Compact Smartbar grid adapted to `FlorisImeSizing.smartbarHeight` (~40-48 dp). */
        val Smartbar = DotMatrixGridSpec(columns = 77, rows = 13)

        /** Taller standalone grid for 64-80 dp voice surfaces. */
        val Standalone = DotMatrixGridSpec(columns = 101, rows = 17)
    }
}

/**
 * Ultra-lightweight, zero-allocation on-the-fly sinusoidal dot-matrix synthesizer.
 *
 * Uses a single shared 512-entry `FloatArray` sine lookup table (2 KiB) so runtime frame synthesis
 * performs zero `Math.sin` calls and zero heap allocations while producing fresh, organic,
 * non-repeating flowing sine waves anchored strictly to a fixed Cartesian dot grid.
 *
 * Features:
 * - Three clean, incommensurate counter-flowing sine waves (slopes < 0.8 rows/col -> unbroken ribbons).
 * - Voice-energy-driven flow speed and gentle wave-packet drift so waves never loop mechanically.
 * - Direct collapse to a crisp single flat horizontal dotted line when amplitude reaches zero.
 * - Bit-packed `LongArray` matrix (136 B for `77 x 13`) for binary dot visibility and instant
 *   identical-frame suppression.
 */
class DotMatrixSineEngine(
    val spec: DotMatrixGridSpec = DotMatrixGridSpec.Smartbar,
) {
    val columns: Int = spec.columns
    val rows: Int = spec.rows
    private val centerRow: Int = (rows - 1) / 2
    private val centerRowF: Float = (rows - 1) * 0.5f
    private val maxHalfRows: Float = (rows - 1) * 0.5f
    private val wordCount: Int = ((columns * rows) + 63) ushr 6

    private val uPos = FloatArray(columns)
    private val edgeEnvelope = FloatArray(columns)

    /** Current frame binary dot bitset (bit `row * columns + col`). */
    private val activeBits = LongArray(wordCount)

    /** Last emitted frame bitset for zero-allocation identical-frame skip. */
    private val displayedBits = LongArray(wordCount)
    private var hasDisplayedFrame: Boolean = false

    // Continuous incommensurate phases in normalized cycles [0, 1) (wrap cleanly via bitwise mask).
    private var phase0: Float = 0.0f
    private var phase1: Float = 0.37f
    private var phase2: Float = 0.71f
    private var packetDriftPhase: Float = 0.19f
    private var lastAmpForPerturb: Float = 0f

    init {
        val denom = (columns - 1).coerceAtLeast(1).toDouble()
        for (c in 0 until columns) {
            val u = c / denom
            uPos[c] = u.toFloat()
            edgeEnvelope[c] = sin(PI * u).coerceAtLeast(0.0).pow(ENVELOPE_EXPONENT).toFloat()
        }
    }

    /** Clears displayed-frame cache so the next render is guaranteed to emit. */
    fun resetDisplayedState() {
        hasDisplayedFrame = false
        displayedBits.fill(0L)
        lastAmpForPerturb = 0f
    }

    /**
     * Advances wave phases organically based on elapsed [dtMs] and live [amplitude] (`0f..1f`),
     * then synthesizes the binary dot matrix.
     *
     * When [amplitude] is below [FLAT_THRESHOLD], renders a clean static flat horizontal dotted line.
     * Returns `true` if the resulting dot matrix differs from the last committed frame.
     */
    fun renderWaveFrame(amplitude: Float, dtMs: Long): Boolean {
        val amp = amplitude.coerceIn(0f, 1f)
        if (amp <= FLAT_THRESHOLD) {
            lastAmpForPerturb = 0f
            return renderFlatLine()
        }

        val dtSec = (dtMs.coerceIn(0L, 120L)) * 0.001f
        // Voice energy organically accelerates wave travel and injects subtle syllable-driven drift
        // so consecutive utterances never repeat a stiff mechanical loop.
        val speedScale = 0.70f + 1.05f * amp
        val ampDelta = (amp - lastAmpForPerturb).coerceAtLeast(0f)
        lastAmpForPerturb = amp
        val syllableKick = ampDelta * 0.065f

        phase0 = wrapPhase(phase0 + dtSec * WAVE0_SPEED * speedScale + syllableKick)
        phase1 = wrapPhase(phase1 + dtSec * WAVE1_SPEED * speedScale - syllableKick * 1.3f)
        phase2 = wrapPhase(phase2 + dtSec * WAVE2_SPEED * speedScale + syllableKick * 0.8f)
        packetDriftPhase = wrapPhase(packetDriftPhase + dtSec * PACKET_DRIFT_SPEED * (0.6f + amp))

        activeBits.fill(0L)

        val cols = columns
        val maxRow = rows - 1
        val amp0 = amp * maxHalfRows
        val amp1 = amp * WAVE1_WEIGHT * maxHalfRows
        val amp2 = (amp * amp) * WAVE2_WEIGHT * maxHalfRows
        val drawWave2 = amp2 >= 0.35f

        for (c in 0 until cols) {
            val u = uPos[c]
            val baseEnv = edgeEnvelope[c]
            if (baseEnv <= 0.001f) {
                setBit(centerRow * cols + c)
                continue
            }

            // Gentle drifting envelope modulation keeps peaks organically alive across the bar.
            val packetMod = 0.82f + 0.18f * fastSin(u * 0.75f + packetDriftPhase)
            val env = baseEnv * packetMod

            // Wave 0: primary flowing silk sine wave.
            val y0 = fastSin(u * WAVE0_CYCLES + phase0) * amp0 * env
            val r0 = (centerRowF + y0).roundToInt().coerceIn(0, maxRow)
            setBit(r0 * cols + c)

            // Wave 1: counter-flowing secondary sine wave.
            val y1 = fastSin(u * WAVE1_CYCLES + phase1) * amp1 * env
            val r1 = (centerRowF + y1).roundToInt().coerceIn(0, maxRow)
            setBit(r1 * cols + c)

            // Wave 2: crisp shimmer harmonic that blooms during stronger speech.
            if (drawWave2) {
                val y2 = fastSin(u * WAVE2_CYCLES + phase2) * amp2 * env
                val r2 = (centerRowF + y2).roundToInt().coerceIn(0, maxRow)
                setBit(r2 * cols + c)
            }
        }

        return commitIfChanged()
    }

    /** Renders a razor-sharp flat horizontal dotted line along the center row (silence/rest). */
    fun renderFlatLine(): Boolean {
        activeBits.fill(0L)
        val rowBase = centerRow * columns
        for (c in 0 until columns) {
            setBit(rowBase + c)
        }
        return commitIfChanged()
    }

    /** Renders a minimal sparse dotted centerline for the `INACTIVE` state. */
    fun renderInactivePattern(): Boolean {
        activeBits.fill(0L)
        val rowBase = centerRow * columns
        for (c in 0 until columns step 2) {
            setBit(rowBase + c)
        }
        return commitIfChanged()
    }

    /** Renders a restrained static dot-matrix cadence for `PROCESSING` (zero animation). */
    fun renderProcessingPattern(): Boolean {
        activeBits.fill(0L)
        val cols = columns
        val centerCol = (cols - 1) / 2
        val rowBase = centerRow * cols
        for (c in 0 until cols) {
            if (abs(c - centerCol) % 5 <= 2) {
                setBit(rowBase + c)
            }
        }
        if (centerRow > 0 && centerRow < rows - 1) {
            setBit((centerRow - 1) * cols + centerCol)
            setBit((centerRow + 1) * cols + centerCol)
        }
        return commitIfChanged()
    }

    /** Checks whether dot `(row, col)` is active in the currently committed frame. */
    fun isDotActive(row: Int, col: Int): Boolean {
        if (row !in 0 until rows || col !in 0 until columns) return false
        val bit = row * columns + col
        return ((displayedBits[bit ushr 6] ushr (bit and 63)) and 1L) != 0L
    }

    /** Counts active dots in the currently committed frame. */
    fun countActiveDots(): Int {
        var total = 0
        for (i in 0 until wordCount) {
            total += java.lang.Long.bitCount(displayedBits[i])
        }
        return total
    }

    /**
     * Populates [outPoints] with packed `(x, y)` coordinates for all active dots in the currently
     * committed frame using precomputed [colX] and [rowY] grid coordinates.
     *
     * Returns float count (`activeDotCount * 2`) ready for `Canvas.drawPoints`.
     * Performs zero allocations and skips 64 inactive dots in a single branch.
     */
    fun fillActivePoints(
        colX: FloatArray,
        rowY: FloatArray,
        outPoints: FloatArray,
    ): Int {
        if (!hasDisplayedFrame) return 0
        val cols = columns
        val maxRows = rows
        var row = 0
        var col = 0
        var prevBit = 0
        var outIdx = 0

        for (wordIdx in 0 until wordCount) {
            var word = displayedBits[wordIdx]
            if (word == 0L) continue
            val wordBaseBit = wordIdx shl 6
            while (word != 0L) {
                val tz = java.lang.Long.numberOfTrailingZeros(word)
                val bit = wordBaseBit + tz
                col += bit - prevBit
                while (col >= cols) {
                    col -= cols
                    row++
                }
                prevBit = bit
                if (row < maxRows) {
                    outPoints[outIdx++] = colX[col]
                    outPoints[outIdx++] = rowY[row]
                }
                word = word and (word - 1L)
            }
        }
        return outIdx
    }

    private fun setBit(bitIndex: Int) {
        val wordIdx = bitIndex ushr 6
        activeBits[wordIdx] = activeBits[wordIdx] or (1L shl (bitIndex and 63))
    }

    private fun commitIfChanged(): Boolean {
        if (hasDisplayedFrame) {
            var same = true
            for (i in 0 until wordCount) {
                if (activeBits[i] != displayedBits[i]) {
                    same = false
                    break
                }
            }
            if (same) return false
        }
        activeBits.copyInto(displayedBits)
        hasDisplayedFrame = true
        return true
    }

    companion object {
        const val FLAT_THRESHOLD = 0.025f

        private const val LUT_SIZE = 512
        private const val LUT_MASK = LUT_SIZE - 1
        private const val ENVELOPE_EXPONENT = 1.15

        // Clean, distinct, incommensurate spatial frequencies & travel speeds.
        private const val WAVE0_CYCLES = 1.40f
        private const val WAVE1_CYCLES = 2.15f
        private const val WAVE2_CYCLES = 3.05f

        private const val WAVE0_SPEED = 1.15f
        private const val WAVE1_SPEED = -1.53f
        private const val WAVE2_SPEED = 2.27f
        private const val PACKET_DRIFT_SPEED = 0.43f

        private const val WAVE1_WEIGHT = 0.72f
        private const val WAVE2_WEIGHT = 0.48f

        /** Shared 2 KiB sine lookup table (eliminates runtime trig completely). */
        private val SIN_LUT: FloatArray = FloatArray(LUT_SIZE) { i ->
            sin((2.0 * PI * i) / LUT_SIZE.toDouble()).toFloat()
        }

        private fun fastSin(cycles: Float): Float {
            val idx = (cycles * LUT_SIZE).toInt() and LUT_MASK
            return SIN_LUT[idx]
        }

        private fun wrapPhase(phase: Float): Float {
            var p = phase - phase.toInt()
            if (p < 0f) p += 1f
            return p
        }
    }
}
