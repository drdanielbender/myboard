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

class MinimalTextEditTest : FunSpec({
    fun contentBefore(textBefore: String, cursor: Int = textBefore.length): K3Content {
        return K3Content(
            selection = K3TextRange(cursor),
            composition = null,
            surroundingText = K3SurroundingText(textBefore = textBefore),
            inputContext = textBefore.asK3String(),
        )
    }

    test("inserting first emoji into empty field plans InsertAtCursor") {
        val prev = contentBefore("")
        val edit = MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 0 until 0,
            text = "😀",
            newSelection = K3TextRange(2),
        )
        edit shouldBe MinimalTextEdit.InsertAtCursor("😀")
    }

    test("inserting second emoji after first emoji plans pure InsertAtCursor without rewriting first emoji") {
        val prev = contentBefore("😀")
        val edit = MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 0 until 2,
            text = "😀😂",
            newSelection = K3TextRange(4),
        )
        edit shouldBe MinimalTextEdit.InsertAtCursor("😂")
    }

    test("inserting identical emoji twice plans pure InsertAtCursor") {
        val prev = contentBefore("😀")
        val edit = MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 0 until 2,
            text = "😀😀",
            newSelection = K3TextRange(4),
        )
        edit shouldBe MinimalTextEdit.InsertAtCursor("😀")
    }

    test("appending ZWJ and skin-tone emojis plans pure InsertAtCursor") {
        val family = "👨\u200D👩\u200D👧\u200D👦"
        val thumbsUp = "👍🏽"
        val prev = contentBefore(family)
        val edit = MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 0 until family.length,
            text = family + thumbsUp,
            newSelection = K3TextRange(family.length + thumbsUp.length),
        )
        edit shouldBe MinimalTextEdit.InsertAtCursor(thumbsUp)
    }

    test("appending emoji with non-zero surrounding text offset plans pure InsertAtCursor") {
        val prevText = "😀"
        val prev = contentBefore(textBefore = prevText, cursor = 42) // offset = 40
        val edit = MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 40 until 42,
            text = "😀🔥",
            newSelection = K3TextRange(44),
        )
        edit shouldBe MinimalTextEdit.InsertAtCursor("🔥")
    }

    test("appending regular character plans InsertAtCursor") {
        val prev = contentBefore("he")
        val edit = MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 0 until 2,
            text = "hel",
            newSelection = K3TextRange(3),
        )
        edit shouldBe MinimalTextEdit.InsertAtCursor("l")
    }

    test("backspace deleting ASCII char plans DeleteBeforeCursor") {
        val prev = contentBefore("hel")
        val edit = MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 0 until 3,
            text = "he",
            newSelection = K3TextRange(2),
        )
        edit shouldBe MinimalTextEdit.DeleteBeforeCursor(1)
    }

    test("backspace deleting second emoji plans DeleteBeforeCursor(2) without touching first emoji") {
        val prev = contentBefore("😀😂")
        val edit = MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 0 until 4,
            text = "😀",
            newSelection = K3TextRange(2),
        )
        edit shouldBe MinimalTextEdit.DeleteBeforeCursor(2)
    }

    test("backspace deleting ZWJ emoji cluster plans DeleteBeforeCursor of full UTF-16 cluster length") {
        val family = "👨\u200D👩\u200D👧\u200D👦"
        val prev = contentBefore("hi $family")
        val edit = MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 0 until (3 + family.length),
            text = "hi ",
            newSelection = K3TextRange(3),
        )
        edit shouldBe MinimalTextEdit.DeleteBeforeCursor(family.length)
    }

    test("backspace on empty field plans NoOp") {
        val prev = contentBefore("")
        val edit = MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 0 until 0,
            text = "",
            newSelection = K3TextRange(0),
        )
        edit shouldBe MinimalTextEdit.NoOp(updateSelection = false)
    }

    test("transform modifying last character trims unchanged prefix") {
        val prev = contentBefore("hi e")
        val edit = MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 0 until 4,
            text = "hi é",
            newSelection = K3TextRange(4),
        )
        edit shouldBe MinimalTextEdit.ReplaceRange(start = 3, endExclusive = 4, text = "é")
    }

    test("transform replacing emoji with another sharing high surrogate never splits surrogate pair") {
        // 😀 = \uD83D\uDE00, 😁 = \uD83D\uDE01 (share high surrogate \uD83D)
        val prev = contentBefore("😀")
        val edit = MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 0 until 2,
            text = "😁",
            newSelection = K3TextRange(2),
        )
        edit shouldBe MinimalTextEdit.ReplaceRange(start = 0, endExclusive = 2, text = "😁")
    }

    test("transform replacing emoji with another sharing low surrogate never splits surrogate pair") {
        // \uD83D\uDE00 vs \uD83E\uDE00 (share low surrogate \uDE00)
        val oldEmoji = "\uD83D\uDE00"
        val newEmoji = "\uD83E\uDE00"
        val prev = contentBefore(oldEmoji)
        val edit = MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 0 until 2,
            text = newEmoji,
            newSelection = K3TextRange(2),
        )
        edit shouldBe MinimalTextEdit.ReplaceRange(start = 0, endExclusive = 2, text = newEmoji)
    }

    test("mid-prefix change trims both unchanged prefix and suffix") {
        val prev = contentBefore("abcd")
        val edit = MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 0 until 4,
            text = "axcd",
            newSelection = K3TextRange(4),
        )
        edit shouldBe MinimalTextEdit.ReplaceRange(start = 1, endExclusive = 2, text = "x")
    }

    test("non-collapsed selection falls back to ReplaceRange") {
        val prev = K3Content(
            selection = K3TextRange(2, 5),
            composition = null,
            surroundingText = K3SurroundingText(textBefore = "hi", textSelected = "abc"),
            inputContext = "hi".asK3String(),
        )
        val edit = MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 2 until 5,
            text = "😀",
            newSelection = K3TextRange(4),
        )
        edit shouldBe MinimalTextEdit.ReplaceRange(start = 2, endExclusive = 5, text = "😀")
    }

    test("null previousContent or mismatched range falls back to ReplaceRange") {
        MinimalTextEditPlanner.plan(
            previousContent = null,
            range = 0 until 2,
            text = "😀😂",
            newSelection = K3TextRange(4),
        ) shouldBe MinimalTextEdit.ReplaceRange(start = 0, endExclusive = 2, text = "😀😂")

        val prev = contentBefore("😀")
        MinimalTextEditPlanner.plan(
            previousContent = prev,
            range = 0 until 1, // mismatched with prev cursor 2
            text = "x",
            newSelection = K3TextRange(1),
        ) shouldBe MinimalTextEdit.ReplaceRange(start = 0, endExclusive = 1, text = "x")
    }
})
