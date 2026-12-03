/*
 * Copyright (C) 2026 myboard Contributors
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

package de.teamknowledge.myboard.ime

import androidx.compose.ui.geometry.Rect
import dev.patrickgold.florisboard.ime.keyboard3.ImeLayerIds
import dev.patrickgold.florisboard.ime.keyboard3.touch.TouchModelOptions
import dev.patrickgold.florisboard.ime.keyboard3.touch.TouchPopupKey
import org.k3lp.lib.meta.source.SourceFileRef
import org.k3lp.lib.text.asK3String
import org.k3lp.model.key.K3Key
import org.k3lp.model.key.K3KeyId
import org.k3lp.model.layer.K3LayerId
import kotlin.math.abs

/**
 * Isolated myboard helper that augments keyboard3 long-press popups until upstream
 * provides configurable punctuation popups and top-row number hints in keyboard3:
 *
 * 1. Period key (`.`): adds punctuation popups with `?` as default anchored at the bottom-right
 *    and `!` immediately to its left.
 * 2. Top alphabetic row (10-key QWERTZ/QWERTY row when the dedicated number row is off):
 *    prepends `1`..`0` as default selection (index 0) ahead of existing umlauts/accents.
 * 3. Large extended popups (>10 keys): lays out a multi-row grid that stays within `[0, 1]`
 *    horizontally while keeping index 0 directly at the anchor.
 */
object LongPressPopupAugmenter {
    private val ALPHA_LAYERS = setOf(
        ImeLayerIds.Base,
        ImeLayerIds.Shift,
        ImeLayerIds.Caps,
    )

    private val PERIOD_KEY_ID = K3KeyId("period")
    private val PERIOD_OUTPUT = ".".asK3String()
    private val DIGIT_SEVEN_OUTPUT = "7".asK3String()

    val PERIOD_POPUP_SYMBOLS: List<String> = listOf(
        "?",
        "!", ",", ":", ";", "-", "/", "\"", "'", "(", ")", "<", ">", "@", "#", "%", "&", "€", "$",
    )

    val TOP_ROW_DIGITS: List<String> = listOf(
        "1", "2", "3", "4", "5", "6", "7", "8", "9", "0",
    )

    private const val MAX_UPSTREAM_POPUP_SIZE = 10
    private const val MAX_COLS_PER_ROW = 7

    private data object MyboardPopupSourceRef : SourceFileRef {
        override fun toString(): String = "MyboardPopupSourceRef"
    }

    private val periodPopupKeys: List<TouchPopupKey> = PERIOD_POPUP_SYMBOLS.mapIndexed { index, symbol ->
        createPopupKey(id = "myboard-period-$index", symbol = symbol)
    }

    private val topRowDigitPopupKeys: List<TouchPopupKey> = TOP_ROW_DIGITS.map { digit ->
        createPopupKey(id = "myboard-digit-$digit", symbol = digit)
    }

    fun augment(
        layerId: K3LayerId,
        rowIndex: Int,
        rowSize: Int,
        keyIndex: Int,
        key: K3Key,
        existingPopups: List<TouchPopupKey>,
        options: TouchModelOptions,
    ): List<TouchPopupKey> {
        if (layerId !in ALPHA_LAYERS) {
            return existingPopups
        }

        if ((key.id == PERIOD_KEY_ID || key.output == PERIOD_OUTPUT) && existingPopups.isEmpty()) {
            return periodPopupKeys
        }

        if (!options.showNumberRow &&
            rowIndex == 0 &&
            rowSize == TOP_ROW_DIGITS.size &&
            keyIndex in topRowDigitPopupKeys.indices
        ) {
            val digitKey = topRowDigitPopupKeys[keyIndex]
            val digitOutput = digitKey.data.output
            val remaining = existingPopups.filter { it.data.output != digitOutput }
            return buildList(1 + remaining.size) {
                add(digitKey)
                addAll(remaining)
            }
        }

        return existingPopups
    }

    /**
     * Custom extended popup layouts for myboard:
     * 1. Large popups (> [MAX_UPSTREAM_POPUP_SIZE] keys, e.g. period punctuation): lays out a
     *    multi-row (>2) grid that stays within `[0, 1]` horizontally.
     * 2. Top-row `u`/`U` (`7` default) popup: anchors `7` at the bottom-right corner (expanding
     *    only left and up), matching `o`/`9` so `ü` sits immediately to the left of `7`.
     *
     * Returns `null` for all other popups so upstream layout behavior stays untouched.
     */
    fun layoutExtendedPopup(
        extendedKeys: List<TouchPopupKey>,
        anchorBounds: Rect,
    ): List<TouchPopupKey>? {
        val n = extendedKeys.size
        if (anchorBounds.width <= 0f) {
            return null
        }

        if (n > 1 && n <= MAX_UPSTREAM_POPUP_SIZE && extendedKeys[0].data.output == DIGIT_SEVEN_OUTPUT) {
            return layoutBottomRightPopup(extendedKeys, anchorBounds)
        }

        if (n <= MAX_UPSTREAM_POPUP_SIZE) {
            return null
        }

        val nLeftMax = (anchorBounds.left / anchorBounds.width).toInt().coerceAtLeast(0)
        val nRightMax = ((1f - anchorBounds.right) / anchorBounds.width).toInt().coerceAtLeast(0)
        val maxCols = (1 + nLeftMax + nRightMax).coerceAtLeast(1)
        val colsPerRow = minOf(maxCols, MAX_COLS_PER_ROW)

        // For right-side anchors with enough room on the left (e.g. `.`), anchor index 0 at the
        // bottom-right corner so the default symbol sits directly above the key as the rightmost
        // bottom cell and the next symbol (`!`) sits immediately to its left.
        val preferBottomRight = nRightMax <= 1 && nLeftMax >= colsPerRow - 1
        val preferredRight = if (preferBottomRight) 0 else minOf(nRightMax, (colsPerRow - 1) / 2)
        val leftCols = minOf(nLeftMax, colsPerRow - 1 - preferredRight)
        val rightCols = minOf(nRightMax, colsPerRow - 1 - leftCols)
        val colOffsets = (-leftCols..rightCols).toList()

        // Distance-from-anchor column order (0, +1, -1, +2, -2, ...)
        val colsByProximity = colOffsets.sortedWith(
            compareBy<Int> { abs(it) }.thenByDescending { it }
        )

        val result = ArrayList<TouchPopupKey>(n)
        var cursor = 0
        var rowIndex = 0
        while (cursor < n) {
            val count = minOf(colsPerRow, n - cursor)
            val rowCols = if (rowIndex == 0) {
                // Row 0 radiates from anchor so index 0 is always at (0, 0) and nearest symbols sit adjacent
                colsByProximity.take(count)
            } else {
                // Upper rows pick the `count` columns closest to the anchor, ordered left-to-right for paired symbols
                colsByProximity.take(count).sorted()
            }
            val yFactor = -rowIndex
            for (j in 0 until count) {
                val xFactor = rowCols[j]
                val popupKey = extendedKeys[cursor + j]
                val bounds = if (xFactor == 0 && yFactor == 0) {
                    anchorBounds
                } else {
                    anchorBounds.translate(
                        translateX = xFactor * anchorBounds.width,
                        translateY = yFactor * anchorBounds.height,
                    )
                }
                result.add(popupKey.withNewBounds(bounds))
            }
            cursor += count
            rowIndex++
        }
        return result
    }

    /**
     * 2-row layout expanding strictly left and up from [anchorBounds] so index 0 stays at the
     * bottom-right corner (matching upstream's right-edge layout on `o`/`9`).
     */
    private fun layoutBottomRightPopup(
        extendedKeys: List<TouchPopupKey>,
        anchorBounds: Rect,
    ): List<TouchPopupKey> {
        val n = extendedKeys.size
        val isMultiLine = n > 5
        var nLeftUsed0 = 0
        var nLeftUsed1 = 0
        var nTopUsed1 = 0
        return extendedKeys.mapIndexed { index, popupKey ->
            if (index == 0) {
                popupKey.withNewBounds(anchorBounds)
            } else {
                val (xFactor, yFactor) = when {
                    isMultiLine && nLeftUsed0 == 0 -> {
                        -(++nLeftUsed0) to 0
                    }
                    isMultiLine && nTopUsed1 == 0 -> {
                        0 to -(++nTopUsed1)
                    }
                    isMultiLine && nLeftUsed1 < nLeftUsed0 -> {
                        -(++nLeftUsed1) to -1
                    }
                    else -> {
                        -(++nLeftUsed0) to 0
                    }
                }
                popupKey.withNewBounds(
                    anchorBounds.translate(
                        translateX = xFactor * anchorBounds.width,
                        translateY = yFactor * anchorBounds.height,
                    )
                )
            }
        }
    }

    private fun createPopupKey(id: String, symbol: String): TouchPopupKey {
        val output = symbol.asK3String()
        val k3Key = K3Key(
            id = K3KeyId(id),
            output = output,
            origin = MyboardPopupSourceRef,
        )
        return TouchPopupKey(
            bounds = Rect.Zero,
            display = output,
            data = k3Key,
        )
    }
}
