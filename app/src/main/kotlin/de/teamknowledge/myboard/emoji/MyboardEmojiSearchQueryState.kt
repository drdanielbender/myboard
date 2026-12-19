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
import org.k3lp.lib.text.K3Descriptor
import org.k3lp.lib.text.K3String
import org.k3lp.lib.text.K3StringOrDescriptor

/**
 * Pure, immutable state for the in-IME emoji search query bar.
 *
 * Avoids Android `BasicTextField` focus-stealing inside an `InputMethodService` window while
 * still supporting cursor positioning, surrogate-safe deletion, and spacebar cursor swiping.
 */
data class EmojiSearchQueryState(
    val text: String = "",
    val cursor: Int = 0,
) {
    init {
        require(cursor in 0..text.length) {
            "Cursor ($cursor) must be within 0..${text.length}"
        }
    }

    val textBeforeCursor: String
        get() = text.substring(0, cursor)

    val textAfterCursor: String
        get() = text.substring(cursor)

    fun insertText(addition: String): EmojiSearchQueryState {
        if (addition.isEmpty()) return this
        // Keep query single-line and bounded to avoid pathological input
        val sanitized = addition.replace('\n', ' ').replace('\r', ' ')
        val remaining = (MAX_QUERY_LENGTH - text.length).coerceAtLeast(0)
        if (remaining == 0) return this
        val clipped = if (sanitized.length > remaining) {
            clipAtCodePointBoundary(sanitized, remaining)
        } else {
            sanitized
        }
        if (clipped.isEmpty()) return this
        val newText = text.substring(0, cursor) + clipped + text.substring(cursor)
        return EmojiSearchQueryState(
            text = newText,
            cursor = cursor + clipped.length,
        )
    }

    fun backspace(): EmojiSearchQueryState {
        if (cursor <= 0 || text.isEmpty()) return this
        val prevIndex = Character.offsetByCodePoints(text, cursor, -1)
        val newText = text.removeRange(prevIndex, cursor)
        return EmojiSearchQueryState(
            text = newText,
            cursor = prevIndex,
        )
    }

    fun forwardDelete(): EmojiSearchQueryState {
        if (cursor >= text.length || text.isEmpty()) return this
        val nextIndex = Character.offsetByCodePoints(text, cursor, 1)
        val newText = text.removeRange(cursor, nextIndex)
        return EmojiSearchQueryState(
            text = newText,
            cursor = cursor,
        )
    }

    fun moveCursor(deltaCodePoints: Int): EmojiSearchQueryState {
        if (deltaCodePoints == 0 || text.isEmpty()) return this
        var pos = cursor
        if (deltaCodePoints > 0) {
            repeat(deltaCodePoints) {
                if (pos < text.length) {
                    pos = Character.offsetByCodePoints(text, pos, 1)
                }
            }
        } else {
            repeat(-deltaCodePoints) {
                if (pos > 0) {
                    pos = Character.offsetByCodePoints(text, pos, -1)
                }
            }
        }
        return if (pos == cursor) this else copy(cursor = pos)
    }

    fun setCursorClamped(rawOffset: Int): EmojiSearchQueryState {
        var clamped = rawOffset.coerceIn(0, text.length)
        // Avoid landing inside a UTF-16 surrogate pair
        if (clamped > 0 && clamped < text.length &&
            Character.isLowSurrogate(text[clamped]) &&
            Character.isHighSurrogate(text[clamped - 1])
        ) {
            clamped++
        }
        return if (clamped == cursor) this else copy(cursor = clamped)
    }

    fun clear(): EmojiSearchQueryState = Empty

    companion object {
        const val MAX_QUERY_LENGTH = 64
        val Empty = EmojiSearchQueryState("", 0)

        private fun clipAtCodePointBoundary(text: String, maxChars: Int): String {
            if (text.length <= maxChars) return text
            if (maxChars <= 0) return ""
            val end = if (Character.isHighSurrogate(text[maxChars - 1])) maxChars - 1 else maxChars
            return text.substring(0, end)
        }
    }
}

/**
 * Outcome of intercepting a single keyboard emission while Emoji Search is active.
 */
sealed interface EmojiSearchEmitOutcome {
    /** Query text or cursor changed; optionally unshift manual/auto Shift state after typing a char. */
    data class QueryUpdated(
        val newState: EmojiSearchQueryState,
        val shouldUnshiftAfterChar: Boolean = false,
    ) : EmojiSearchEmitOutcome

    /** Return to the full categorized Emoji Picker. */
    data object ExitToEmojiPicker : EmojiSearchEmitOutcome

    /** Close Emoji Search and switch directly back to the text keyboard. */
    data object ExitToTextPanel : EmojiSearchEmitOutcome

    /** Close Emoji Search and let the main ImeController handle a system/window descriptor. */
    data class ExitAndForwardDescriptor(val descriptor: K3Descriptor) : EmojiSearchEmitOutcome

    /** Intentionally absorbed (e.g., Enter with non-empty query does not send the host app's message). */
    data object ConsumedNoOp : EmojiSearchEmitOutcome
}

/**
 * Pure reducer mapping intercepted [K3StringOrDescriptor] emissions from `ImeKeyboardBox` into
 * [EmojiSearchEmitOutcome] transitions.
 */
object EmojiSearchEmitReducer {
    fun reduce(
        state: EmojiSearchQueryState,
        emitted: K3StringOrDescriptor,
    ): EmojiSearchEmitOutcome {
        return when (emitted) {
            is K3String -> {
                val inserted = emitted.toText()
                if (inserted.isEmpty()) {
                    EmojiSearchEmitOutcome.ConsumedNoOp
                } else {
                    EmojiSearchEmitOutcome.QueryUpdated(
                        newState = state.insertText(inserted),
                        shouldUnshiftAfterChar = true,
                    )
                }
            }
            is K3Descriptor -> when (emitted) {
                ImeActions.Backspace -> EmojiSearchEmitOutcome.QueryUpdated(state.backspace())
                ImeActions.Delete -> EmojiSearchEmitOutcome.QueryUpdated(state.forwardDelete())
                ImeActions.ArrowLeft -> EmojiSearchEmitOutcome.QueryUpdated(state.moveCursor(-1))
                ImeActions.ArrowRight -> EmojiSearchEmitOutcome.QueryUpdated(state.moveCursor(1))
                ImeActions.ShowMediaPanel -> EmojiSearchEmitOutcome.ExitToEmojiPicker
                ImeActions.ShowTextPanel -> EmojiSearchEmitOutcome.ExitToTextPanel
                ImeActions.Enter -> {
                    if (state.text.isEmpty()) {
                        EmojiSearchEmitOutcome.ExitToTextPanel
                    } else {
                        // Never forward Enter to the host app while searching so users don't
                        // accidentally send a half-written message.
                        EmojiSearchEmitOutcome.ConsumedNoOp
                    }
                }
                ImeActions.HideImeWindow,
                ImeActions.ShowClipboardPanel,
                ImeActions.Settings,
                ImeActions.ShowInputMethodPicker,
                ImeActions.SwitchToPrevInputMethod,
                ImeActions.SwitchToNextInputMethod,
                ImeActions.ToggleFloatingWindow,
                ImeActions.ToggleCompactLayout,
                ImeActions.ToggleResizeMode,
                ImeActions.CompactLayoutToLeft,
                ImeActions.CompactLayoutToRight -> {
                    EmojiSearchEmitOutcome.ExitAndForwardDescriptor(emitted)
                }
                else -> EmojiSearchEmitOutcome.ConsumedNoOp
            }
        }
    }
}
