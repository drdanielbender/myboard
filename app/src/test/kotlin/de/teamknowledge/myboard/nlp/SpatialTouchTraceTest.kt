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

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

class SpatialTouchTraceTest : FunSpec({
    // Normalized 11-column QWERTZ layout matching standard German smartphone touch geometry
    fun buildQwertzGeometry(): SpatialKeyGeometry {
        val kw = 1f / 11f
        val kh = 1f / 4f
        val rows = listOf(
            0.0f to "qwertzuiopü",
            0.35f to "asdfghjklöä",
            1.5f to "yxcvbnm",
        )
        val rects = mutableListOf<KeyRectDescriptor>()
        rows.forEachIndexed { rowIdx, (xOff, chars) ->
            chars.forEachIndexed { colIdx, ch ->
                rects.add(
                    KeyRectDescriptor(
                        char = ch,
                        centerX = (xOff + colIdx + 0.5f) * kw,
                        centerY = (rowIdx + 0.5f) * kh,
                        width = kw,
                        height = kh,
                    )
                )
            }
        }
        return SpatialKeyGeometry.fromKeyRects(rects).shouldNotBeNull()
    }

    fun keyCenter(geom: SpatialKeyGeometry, ch: Char): Pair<Float, Float> {
        val kw = 1f / 11f
        val kh = 1f / 4f
        val rows = listOf(
            0.0f to "qwertzuiopü",
            0.35f to "asdfghjklöä",
            1.5f to "yxcvbnm",
        )
        rows.forEachIndexed { rowIdx, (xOff, chars) ->
            val col = chars.indexOf(ch.lowercaseChar())
            if (col >= 0) {
                return ((xOff + col + 0.5f) * kw) to ((rowIdx + 0.5f) * kh)
            }
        }
        error("Key $ch not found")
    }

    test("left-edge vs right-edge tap on 'r' disambiguates equal-frequency Danke vs Dankt") {
        val geom = buildQwertzGeometry()
        // Deliberately give Danke and Dankt identical frequency so only spatial coordinates decide
        val equalDict = BilingualDictionaryEngine.fromTsvLines(
            deLines = listOf("Danke\t160", "Dankt\t160"),
            enLines = emptyList(),
        )
        val kw = geom.keyWidth

        // Tap left edge of 'r' (shifted 0.42 key-widths toward 'e')
        val leftBuf = TouchTraceBuffer()
        for (ch in "Dank") {
            val (cx, cy) = keyCenter(geom, ch)
            leftBuf.recordTap(ch, cx, cy, geom, isPrivate = false)
        }
        val (rx, ry) = keyCenter(geom, 'r')
        leftBuf.recordTap('r', rx - 0.42f * kw, ry, geom, isPrivate = false)

        val leftTrace = leftBuf.snapshotForWord("Dankr").shouldNotBeNull()
        val leftResults = equalDict.suggest("Dankr", languageBias = LanguageBias.DE, touchTrace = leftTrace)
        leftResults.first().word shouldBe "Danke"
        leftResults.first().editCost shouldBeLessThan 0.25

        // Tap right edge of 'r' (shifted 0.42 key-widths toward 't')
        val rightBuf = TouchTraceBuffer()
        for (ch in "Dank") {
            val (cx, cy) = keyCenter(geom, ch)
            rightBuf.recordTap(ch, cx, cy, geom, isPrivate = false)
        }
        rightBuf.recordTap('r', rx + 0.42f * kw, ry, geom, isPrivate = false)

        val rightTrace = rightBuf.snapshotForWord("Dankr").shouldNotBeNull()
        val rightResults = equalDict.suggest("Dankr", languageBias = LanguageBias.DE, touchTrace = rightTrace)
        rightResults.first().word shouldBe "Dankt"
        rightResults.first().editCost shouldBeLessThan 0.25
    }

    test("two borderline edge taps in 'frklappt' dramatically lower edit cost for 'geklappt'") {
        val geom = buildQwertzGeometry()
        val dict = BilingualDictionaryEngine.fromTsvLines(
            deLines = listOf("geklappt\t126"),
            enLines = emptyList(),
        )
        val kw = geom.keyWidth
        val buf = TouchTraceBuffer()
        val (fx, fy) = keyCenter(geom, 'f')
        val (rx, ry) = keyCenter(geom, 'r')
        // Right edge of 'f' (near 'g') + left edge of 'r' (near 'e')
        buf.recordTap('f', fx + 0.42f * kw, fy, geom, isPrivate = false)
        buf.recordTap('r', rx - 0.42f * kw, ry, geom, isPrivate = false)
        for (ch in "klappt") {
            val (cx, cy) = keyCenter(geom, ch)
            buf.recordTap(ch, cx, cy, geom, isPrivate = false)
        }
        val trace = buf.snapshotForWord("frklappt").shouldNotBeNull()

        val discreteCost = dict.suggest("frklappt", languageBias = LanguageBias.DE).first().editCost
        val spatialCand = dict.suggest("frklappt", languageBias = LanguageBias.DE, touchTrace = trace).first()
        spatialCand.word shouldBe "geklappt"
        spatialCand.editCost shouldBeLessThan (discreteCost * 0.55)
    }

    test("TouchTraceBuffer enforces exact alignment, backspace popping, and privacy clearing") {
        val geom = buildQwertzGeometry()
        val buf = TouchTraceBuffer()
        for (ch in "Danz") {
            val (cx, cy) = keyCenter(geom, ch)
            buf.recordTap(ch, cx, cy, geom, isPrivate = false)
        }
        // Mismatched word (e.g. pasted text) safely falls back to null
        buf.snapshotForWord("Danke").shouldBeNull()

        // Backspace pops 'z', then typing 'k' aligns with "Dank"
        buf.recordBackspace()
        val (kx, ky) = keyCenter(geom, 'k')
        buf.recordTap('k', kx, ky, geom, isPrivate = false)
        buf.snapshotForWord("Dank").shouldNotBeNull()

        // Space or private mode immediately clears RAM buffer
        buf.recordTap(' ', 0.5f, 0.9f, geom, isPrivate = false)
        buf.snapshotForWord("Dank").shouldBeNull()

        buf.recordTap('a', 0.1f, 0.4f, geom, isPrivate = true)
        buf.snapshotForWord("a").shouldBeNull()
    }
})
