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

package de.teamknowledge.myboard.emoji

import dev.patrickgold.florisboard.ime.keyboard3.ImeActions
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.k3lp.lib.text.asK3String

class MyboardEmojiSearchQueryStateTest : FunSpec({
    test("insert, mid-word edit, backspace, and forward delete maintain cursor accurately") {
        var state = EmojiSearchQueryState.Empty
        state = state.insertText("herz")
        state shouldBe EmojiSearchQueryState("herz", 4)

        state = state.moveCursor(-2)
        state shouldBe EmojiSearchQueryState("herz", 2)
        state.textBeforeCursor shouldBe "he"
        state.textAfterCursor shouldBe "rz"

        state = state.insertText("X")
        state shouldBe EmojiSearchQueryState("heXrz", 3)

        state = state.backspace()
        state shouldBe EmojiSearchQueryState("herz", 2)

        state = state.forwardDelete()
        state shouldBe EmojiSearchQueryState("hez", 2)

        state = state.clear()
        state shouldBe EmojiSearchQueryState.Empty
    }

    test("handles UTF-16 surrogate pairs cleanly on backspace, forward delete, cursor move, and tap clamp") {
        // 😀 is 2 UTF-16 code units (\uD83D\uDE00)
        var state = EmojiSearchQueryState.Empty.insertText("a😀b")
        state shouldBe EmojiSearchQueryState("a😀b", 4)

        // Move left across 'b', then across '😀' (2 UTF-16 units in one step)
        state = state.moveCursor(-1)
        state.cursor shouldBe 3
        state = state.moveCursor(-1)
        state.cursor shouldBe 1

        // Clamping inside the middle of a surrogate pair advances to after the pair
        state.setCursorClamped(2).cursor shouldBe 3

        // Forward delete removes full surrogate pair
        state = state.forwardDelete()
        state shouldBe EmojiSearchQueryState("ab", 1)

        // Backspace removes surrogate pair cleanly from end
        val withEmoji = EmojiSearchQueryState.Empty.insertText("hi😀")
        withEmoji.backspace() shouldBe EmojiSearchQueryState("hi", 2)
    }

    test("sanitizes newlines and enforces MAX_QUERY_LENGTH without splitting surrogates") {
        val withNewline = EmojiSearchQueryState.Empty.insertText("red\nheart")
        withNewline.text shouldBe "red heart"

        val maxPrefix = "a".repeat(EmojiSearchQueryState.MAX_QUERY_LENGTH - 1)
        val clipped = EmojiSearchQueryState(maxPrefix, maxPrefix.length).insertText("😀")
        clipped.text shouldBe maxPrefix
    }

    test("reducer routes characters, editing actions, navigation, Enter, and system descriptors safely") {
        val empty = EmojiSearchQueryState.Empty

        // Typing a letter updates query and requests unshift
        EmojiSearchEmitReducer.reduce(empty, "h".asK3String()) shouldBe EmojiSearchEmitOutcome.QueryUpdated(
            newState = EmojiSearchQueryState("h", 1),
            shouldUnshiftAfterChar = true,
        )

        val typed = EmojiSearchQueryState("herz", 4)

        // Backspace & cursor arrows edit query without requesting unshift
        EmojiSearchEmitReducer.reduce(typed, ImeActions.Backspace) shouldBe EmojiSearchEmitOutcome.QueryUpdated(
            newState = EmojiSearchQueryState("her", 3),
            shouldUnshiftAfterChar = false,
        )
        EmojiSearchEmitReducer.reduce(typed, ImeActions.ArrowLeft) shouldBe EmojiSearchEmitOutcome.QueryUpdated(
            newState = EmojiSearchQueryState("herz", 3),
            shouldUnshiftAfterChar = false,
        )

        // Enter with non-empty query is absorbed (never accidentally sends message in host app)
        EmojiSearchEmitReducer.reduce(typed, ImeActions.Enter) shouldBe EmojiSearchEmitOutcome.ConsumedNoOp
        // Enter with empty query exits straight to text panel
        EmojiSearchEmitReducer.reduce(empty, ImeActions.Enter) shouldBe EmojiSearchEmitOutcome.ExitToTextPanel

        // Mode switches and system descriptors
        EmojiSearchEmitReducer.reduce(typed, ImeActions.ShowMediaPanel) shouldBe EmojiSearchEmitOutcome.ExitToEmojiPicker
        EmojiSearchEmitReducer.reduce(typed, ImeActions.ShowTextPanel) shouldBe EmojiSearchEmitOutcome.ExitToTextPanel
        EmojiSearchEmitReducer.reduce(typed, ImeActions.HideImeWindow) shouldBe
            EmojiSearchEmitOutcome.ExitAndForwardDescriptor(ImeActions.HideImeWindow)
        EmojiSearchEmitReducer.reduce(typed, ImeActions.Settings) shouldBe
            EmojiSearchEmitOutcome.ExitAndForwardDescriptor(ImeActions.Settings)
    }
})
