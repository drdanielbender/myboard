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

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.k3lp.lib.text.asK3String
import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3SurroundingText
import org.k3lp.runtime.K3TextRange

class BackspaceContextHelperTest : FunSpec({
    fun content(textBefore: String, cursor: Int, selectionEnd: Int = cursor): K3Content {
        return K3Content(
            selection = K3TextRange(cursor, selectionEnd),
            composition = null,
            surroundingText = K3SurroundingText(textBefore = textBefore),
            inputContext = textBefore.asK3String(),
        )
    }

    test("needsContextRefresh is true when offset > 0 and textBefore is below threshold") {
        val depleted = content(textBefore = "", cursor = 3)
        BackspaceContextHelper.needsContextRefresh(depleted) shouldBe true

        val low = content(textBefore = "😀".repeat(10), cursor = 25) // len 20 < 24, offset 5
        BackspaceContextHelper.needsContextRefresh(low) shouldBe true
    }

    test("needsContextRefresh is false when offset is 0 even if textBefore is short or empty") {
        BackspaceContextHelper.needsContextRefresh(content(textBefore = "", cursor = 0)) shouldBe false
        BackspaceContextHelper.needsContextRefresh(content(textBefore = "😀", cursor = 2)) shouldBe false
    }

    test("needsContextRefresh is false when textBefore already has enough context") {
        val plenty = content(textBefore = "a".repeat(30), cursor = 80)
        BackspaceContextHelper.needsContextRefresh(plenty) shouldBe false
    }

    test("needsContextRefresh is false when selection is not collapsed") {
        val selected = content(textBefore = "", cursor = 10, selectionEnd = 15)
        BackspaceContextHelper.needsContextRefresh(selected) shouldBe false
    }

    test("sanitizeRefreshedSurrounding drops leading orphan low surrogate when truncated from left") {
        val emoji = "😀" // \uD83D\uDE00
        val truncated = "${emoji[1]}abc" // leading low surrogate \uDE00
        val surrounding = K3SurroundingText(textBefore = truncated)
        val sanitized = BackspaceContextHelper.sanitizeRefreshedSurrounding(
            selection = K3TextRange(53),
            surrounding = surrounding,
        )
        sanitized.textBefore shouldBe "abc"
    }

    test("sanitizeRefreshedSurrounding preserves intact emoji at start of textBefore") {
        val surrounding = K3SurroundingText(textBefore = "😀😂")
        val sanitized = BackspaceContextHelper.sanitizeRefreshedSurrounding(
            selection = K3TextRange(54),
            surrounding = surrounding,
        )
        sanitized.textBefore shouldBe "😀😂"
    }

    test("sanitizeRefreshedSurrounding does not trim when selection equals textBefore length") {
        val loneLow = "\uDE00abc"
        val surrounding = K3SurroundingText(textBefore = loneLow)
        val sanitized = BackspaceContextHelper.sanitizeRefreshedSurrounding(
            selection = K3TextRange(loneLow.length),
            surrounding = surrounding,
        )
        sanitized.textBefore shouldBe loneLow
    }
})
