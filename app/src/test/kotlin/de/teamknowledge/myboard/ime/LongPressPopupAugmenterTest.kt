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

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import dev.patrickgold.florisboard.ime.keyboard3.ImeLayerIds
import dev.patrickgold.florisboard.ime.keyboard3.interaction.layoutExtendedLongPressKeys
import dev.patrickgold.florisboard.ime.keyboard3.touch.TouchModelOptions
import dev.patrickgold.florisboard.ime.keyboard3.touch.TouchPopupKey
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.floats.shouldBeGreaterThanOrEqual
import io.kotest.matchers.floats.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.k3lp.lib.meta.source.SourceFileRef
import org.k3lp.lib.text.K3String
import org.k3lp.lib.text.asK3String
import org.k3lp.model.key.K3Key
import org.k3lp.model.key.K3KeyId
import org.k3lp.model.layer.K3LayerId

private data object TestSourceRef : SourceFileRef {
    override fun toString(): String = "TestSourceRef"
}

private fun testKey(id: String, output: String): K3Key {
    return K3Key(
        id = K3KeyId(id),
        output = output.asK3String(),
        origin = TestSourceRef,
    )
}

private fun testPopup(id: String, output: String): TouchPopupKey {
    val key = testKey(id, output)
    return TouchPopupKey(
        bounds = Rect.Zero,
        display = output.asK3String(),
        data = key,
    )
}

private fun List<TouchPopupKey>.outputs(): List<String> {
    return map { (it.data.output as K3String).toText() }
}

class LongPressPopupAugmenterTest : FunSpec({
    val defaultOptions = TouchModelOptions.Default.copy(showNumberRow = false)
    val withNumberRowOptions = TouchModelOptions.Default.copy(showNumberRow = true)

    test("period key on base and shift gets ? default, ! next, and all requested punctuation symbols") {
        val expected = listOf(
            "?", "!", ",", ":", ";", "-", "/", "\"", "'", "(", ")", "<", ">", "@", "#", "%", "&", "€", "$",
        )
        val periodKey = testKey("period", ".")

        for (layerId in listOf(ImeLayerIds.Base, ImeLayerIds.Shift, ImeLayerIds.Caps)) {
            val result = LongPressPopupAugmenter.augment(
                layerId = layerId,
                rowIndex = 3,
                rowSize = 6,
                keyIndex = 4,
                key = periodKey,
                existingPopups = emptyList(),
                options = defaultOptions,
            )
            result.outputs() shouldContainExactly expected
        }
    }

    test("period key preserves explicit layout popups and is untouched on numeric/symbol layers") {
        val periodKey = testKey("period", ".")
        val customPopups = listOf(testPopup("custom", "…"))

        LongPressPopupAugmenter.augment(
            layerId = ImeLayerIds.Base,
            rowIndex = 3,
            rowSize = 6,
            keyIndex = 4,
            key = periodKey,
            existingPopups = customPopups,
            options = defaultOptions,
        ).outputs() shouldContainExactly listOf("…")

        for (layerId in listOf(ImeLayerIds.Numpad, ImeLayerIds.Telpad, K3LayerId("symbol-1"), K3LayerId("numeric"))) {
            LongPressPopupAugmenter.augment(
                layerId = layerId,
                rowIndex = 3,
                rowSize = 6,
                keyIndex = 4,
                key = periodKey,
                existingPopups = emptyList(),
                options = defaultOptions,
            ) shouldBe emptyList()
        }
    }

    test("top QWERTZ row gets 1-0 as default selection ahead of existing umlauts") {
        val letters = listOf("q", "w", "e", "r", "t", "z", "u", "i", "o", "p")
        val expectedDigits = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")

        letters.forEachIndexed { idx, letter ->
            val existing = when (letter) {
                "u" -> listOf(testPopup("u-umlaut", "ü"), testPopup("u-grave", "ù"))
                "o" -> listOf(testPopup("o-umlaut", "ö"), testPopup("o-acute", "ó"))
                else -> emptyList()
            }
            val result = LongPressPopupAugmenter.augment(
                layerId = ImeLayerIds.Base,
                rowIndex = 0,
                rowSize = 10,
                keyIndex = idx,
                key = testKey(letter, letter),
                existingPopups = existing,
                options = defaultOptions,
            )
            result.first().data.output shouldBe expectedDigits[idx].asK3String()
            if (letter == "u") {
                result.outputs() shouldContainExactly listOf("7", "ü", "ù")
            }
            if (letter == "o") {
                result.outputs() shouldContainExactly listOf("9", "ö", "ó")
            }
        }
    }

    test("top row deduplicates existing digit and applies on shift layer too") {
        val uUpperKey = testKey("U", "U")
        val existing = listOf(testPopup("U-umlaut", "Ü"), testPopup("7", "7"))
        val result = LongPressPopupAugmenter.augment(
            layerId = ImeLayerIds.Shift,
            rowIndex = 0,
            rowSize = 10,
            keyIndex = 6,
            key = uUpperKey,
            existingPopups = existing,
            options = defaultOptions,
        )
        result.outputs() shouldContainExactly listOf("7", "Ü")
    }

    test("non-top rows and showNumberRow=true keep original umlaut defaults") {
        val aKey = testKey("a", "a")
        val aPopups = listOf(testPopup("a-umlaut", "ä"))
        LongPressPopupAugmenter.augment(
            layerId = ImeLayerIds.Base,
            rowIndex = 1,
            rowSize = 9,
            keyIndex = 0,
            key = aKey,
            existingPopups = aPopups,
            options = defaultOptions,
        ).outputs() shouldContainExactly listOf("ä")

        val uKey = testKey("u", "u")
        val uPopups = listOf(testPopup("u-umlaut", "ü"))
        LongPressPopupAugmenter.augment(
            layerId = ImeLayerIds.Base,
            rowIndex = 0,
            rowSize = 10,
            keyIndex = 6,
            key = uKey,
            existingPopups = uPopups,
            options = withNumberRowOptions,
        ).outputs() shouldContainExactly listOf("ü")
    }

    test("large popup layout returns null for <=10 keys and lays out 19 period keys in bounds without overlap") {
        val anchor = Rect(
            offset = Offset(0.74f, 0.4825f),
            size = Size(0.1f, 0.225f),
        )
        val smallPopups = (1..7).map { testPopup("k$it", "$it") }
        LongPressPopupAugmenter.layoutExtendedPopup(smallPopups, anchor).shouldBeNull()

        val periodPopups = LongPressPopupAugmenter.augment(
            layerId = ImeLayerIds.Base,
            rowIndex = 3,
            rowSize = 6,
            keyIndex = 4,
            key = testKey("period", "."),
            existingPopups = emptyList(),
            options = defaultOptions,
        )
        val laidOut = layoutExtendedLongPressKeys(periodPopups, anchor)
        laidOut.size shouldBe 19

        // Default '?' is anchored at the bottom-right corner and '!' sits immediately to its left
        laidOut[0].data.output shouldBe "?".asK3String()
        laidOut[0].bounds shouldBe anchor
        laidOut[1].data.output shouldBe "!".asK3String()
        laidOut[1].bounds.top shouldBe anchor.top
        laidOut[1].bounds.right shouldBe anchor.left

        // Every cell stays inside [0, 1] x [0, 1] and never extends right of or below '?'
        for (popup in laidOut) {
            popup.bounds.left shouldBeGreaterThanOrEqual 0f
            popup.bounds.right shouldBeLessThanOrEqual anchor.right
            popup.bounds.top shouldBeGreaterThanOrEqual 0f
            popup.bounds.bottom shouldBeLessThanOrEqual anchor.bottom
        }

        // No overlapping cells (using slight inset to ignore shared borders)
        for (i in laidOut.indices) {
            for (j in i + 1 until laidOut.size) {
                val a = laidOut[i].bounds.deflate(0.001f)
                val b = laidOut[j].bounds.deflate(0.001f)
                (!a.overlaps(b)).shouldBeTrue()
            }
        }

        // Paired symbols stay in left-to-right reading order on the same row
        val bySymbol = laidOut.associateBy { (it.data.output as K3String).toText() }
        val openParen = bySymbol["("].shouldNotBeNull()
        val closeParen = bySymbol[")"].shouldNotBeNull()
        openParen.bounds.top shouldBe closeParen.bounds.top
        (openParen.bounds.left < closeParen.bounds.left).shouldBeTrue()

        val openAngle = bySymbol["<"].shouldNotBeNull()
        val closeAngle = bySymbol[">"].shouldNotBeNull()
        openAngle.bounds.top shouldBe closeAngle.bounds.top
        (openAngle.bounds.left < closeAngle.bounds.left).shouldBeTrue()
    }

    test("u popup anchors 7 at bottom-right and places umlaut immediately to its left like o/9") {
        val uAnchor = Rect(
            offset = Offset(0.6f, -0.2675f),
            size = Size(0.1f, 0.225f),
        )
        val uPopups = LongPressPopupAugmenter.augment(
            layerId = ImeLayerIds.Base,
            rowIndex = 0,
            rowSize = 10,
            keyIndex = 6,
            key = testKey("u", "u"),
            existingPopups = listOf(
                testPopup("u-umlaut", "ü"),
                testPopup("u-charon", "ū"),
                testPopup("u-grave", "ù"),
                testPopup("u-caret", "û"),
                testPopup("u-acute", "ú"),
            ),
            options = defaultOptions,
        )
        val laidOut = layoutExtendedLongPressKeys(uPopups, uAnchor)
        laidOut.size shouldBe 6

        val seven = laidOut[0]
        val umlaut = laidOut[1]
        seven.data.output shouldBe "7".asK3String()
        umlaut.data.output shouldBe "ü".asK3String()
        seven.bounds shouldBe uAnchor

        // 7 must be the bottom-most and right-most cell (nothing to its right or below)
        for (popup in laidOut) {
            popup.bounds.right shouldBeLessThanOrEqual seven.bounds.right
            popup.bounds.bottom shouldBeLessThanOrEqual seven.bounds.bottom
            popup.bounds.left shouldBeGreaterThanOrEqual 0f
        }

        // ü is directly to the left of 7 on the bottom row
        umlaut.bounds.top shouldBe seven.bounds.top
        umlaut.bounds.right shouldBe seven.bounds.left
    }
})
