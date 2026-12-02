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

import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3SurroundingText
import org.k3lp.runtime.K3TextRange

/**
 * Pure text-context extraction and completion-edit planning helpers for `keyboard3` [K3Content].
 */
object MyboardTextContext {
    /** Preceding context budget fetched in `ImeController` for transformer KV-cache sync. */
    const val CONTEXT_CHARS_BEFORE = 384
    /** Following context budget fetched in `ImeController` so mid-word replacements cover full words. */
    const val CONTEXT_CHARS_AFTER = 64

    data class ParsedContext(
        val precedingContext: String,
        val currentWord: String,
        val wordStartInBefore: Int,
        val isPostSpace: Boolean,
        val isSentenceStart: Boolean,
        val wordBeforeCursor: String = currentWord,
        val wordAfterCursor: String = "",
    ) {
        /** True when the collapsed cursor sits strictly inside a word (letters on both sides). */
        val isCursorInsideWord: Boolean
            get() = wordBeforeCursor.isNotEmpty() && wordAfterCursor.isNotEmpty()
    }

    data class TextReplacePlan(
        val charsToDeleteBeforeCursor: Int,
        val textToInsert: String,
        val newSurroundingText: K3SurroundingText,
        val newSelection: K3TextRange,
        val charsToDeleteAfterCursor: Int = 0,
    )

    /**
     * Parses [content] into the active word at the cursor (spanning both sides if the cursor is
     * in the middle of a word) and the preceding context.
     * Returns null when the selection is not collapsed (user has a range selected).
     */
    fun parse(content: K3Content): ParsedContext? {
        if (content.selection.isNotCollapsed()) return null
        val textBefore = content.surroundingText.textBefore
        val textAfter = content.surroundingText.textAfter
        var idx = textBefore.length
        while (idx > 0 && isWordChar(textBefore, idx - 1)) {
            idx--
        }
        // Strip leading apostrophe/hyphen if any
        while (idx < textBefore.length && !textBefore[idx].isLetter()) {
            idx++
        }
        val wordBeforeCursor = textBefore.substring(idx)
        val wordAfterCursor = if (wordBeforeCursor.isNotEmpty() && textAfter.isNotEmpty()) {
            scanWordSuffixAfterCursor(wordBeforeCursor, textAfter)
        } else {
            ""
        }
        val currentWord = wordBeforeCursor + wordAfterCursor
        val rawPreceding = textBefore.substring(0, idx)
        val preceding = if (rawPreceding.length > CONTEXT_CHARS_BEFORE) {
            rawPreceding.takeLast(CONTEXT_CHARS_BEFORE)
        } else {
            rawPreceding
        }
        val isPostSpace = currentWord.isEmpty() &&
            textBefore.isNotEmpty() &&
            textBefore.last().isWhitespace()
        val trimmedPrev = preceding.trimEnd()
        val isSentenceStart = trimmedPrev.isEmpty() ||
            trimmedPrev.last() in SENTENCE_ENDERS ||
            preceding.endsWith("\n")

        return ParsedContext(
            precedingContext = preceding,
            currentWord = currentWord,
            wordStartInBefore = idx,
            isPostSpace = isPostSpace,
            isSentenceStart = isSentenceStart,
            wordBeforeCursor = wordBeforeCursor,
            wordAfterCursor = wordAfterCursor,
        )
    }

    /**
     * Plans a clean completion edit (replacing the active word — including any suffix after the
     * cursor when the cursor is in the middle of a word — or inserting a next-word prediction if
     * post-space/punctuation) with smart spacing.
     */
    fun planCompletion(
        content: K3Content,
        candidateText: String,
    ): TextReplacePlan? {
        if (candidateText.isEmpty() || content.selection.isNotCollapsed()) return null
        val parsed = parse(content) ?: return null
        val textBefore = content.surroundingText.textBefore
        val remainingTextAfter = content.surroundingText.textAfter.substring(parsed.wordAfterCursor.length)

        val needsLeadingSpace = parsed.currentWord.isEmpty() &&
            textBefore.isNotEmpty() &&
            !textBefore.last().isWhitespace() &&
            textBefore.last() !in NO_LEADING_SPACE_AFTER

        val needsTrailingSpace = remainingTextAfter.isEmpty() || (
            !remainingTextAfter.first().isWhitespace() &&
                remainingTextAfter.first() !in NO_TRAILING_SPACE_BEFORE &&
                !isClosingQuoteBeforeSpaceOrEnd(remainingTextAfter)
            )

        val insertText = buildString(candidateText.length + 2) {
            if (needsLeadingSpace) append(' ')
            append(candidateText)
            if (needsTrailingSpace) append(' ')
        }

        return planReplaceAroundCursor(
            content = content,
            charsToDeleteBefore = parsed.wordBeforeCursor.length,
            charsToDeleteAfter = parsed.wordAfterCursor.length,
            textToInsert = insertText,
        )
    }

    /**
     * Plans replacing [charsToDelete] UTF-16 code units before the collapsed cursor with [textToInsert].
     */
    fun planReplaceBeforeCursor(
        content: K3Content,
        charsToDelete: Int,
        textToInsert: String,
    ): TextReplacePlan? = planReplaceAroundCursor(
        content = content,
        charsToDeleteBefore = charsToDelete,
        charsToDeleteAfter = 0,
        textToInsert = textToInsert,
    )

    /**
     * Plans replacing [charsToDeleteBefore] UTF-16 code units before and [charsToDeleteAfter]
     * UTF-16 code units after the collapsed cursor with [textToInsert].
     */
    fun planReplaceAroundCursor(
        content: K3Content,
        charsToDeleteBefore: Int,
        charsToDeleteAfter: Int,
        textToInsert: String,
    ): TextReplacePlan? {
        if (content.selection.isNotCollapsed()) return null
        val textBefore = content.surroundingText.textBefore
        val textAfter = content.surroundingText.textAfter
        val safeDeleteBefore = charsToDeleteBefore.coerceIn(0, textBefore.length)
        val safeDeleteAfter = charsToDeleteAfter.coerceIn(0, textAfter.length)
        val newTextBefore = textBefore.substring(0, textBefore.length - safeDeleteBefore) + textToInsert
        val newTextAfter = textAfter.substring(safeDeleteAfter)
        val newCursor = (content.selection.min - safeDeleteBefore + textToInsert.length).coerceAtLeast(0)
        val trimmedBefore = if (newTextBefore.length > MAX_STORED_BEFORE_CHARS) {
            newTextBefore.takeLast(MAX_STORED_BEFORE_CHARS)
        } else {
            newTextBefore
        }
        return TextReplacePlan(
            charsToDeleteBeforeCursor = safeDeleteBefore,
            textToInsert = textToInsert,
            newSurroundingText = content.surroundingText.copy(
                textBefore = trimmedBefore,
                textSelected = "",
                textAfter = newTextAfter,
            ),
            newSelection = K3TextRange(newCursor, newCursor),
            charsToDeleteAfterCursor = safeDeleteAfter,
        )
    }

    private fun scanWordSuffixAfterCursor(wordBeforeCursor: String, textAfter: String): String {
        var afterIdx = 0
        while (afterIdx < textAfter.length) {
            val ch = textAfter[afterIdx]
            if (ch.isLetter()) {
                afterIdx++
            } else if (ch == '\'' || ch == '\u2019') {
                val prevIsLetter = if (afterIdx == 0) {
                    wordBeforeCursor.last().isLetter()
                } else {
                    textAfter[afterIdx - 1].isLetter()
                }
                val nextIsLetter = afterIdx + 1 < textAfter.length && textAfter[afterIdx + 1].isLetter()
                if (prevIsLetter && nextIsLetter) {
                    afterIdx++
                } else {
                    break
                }
            } else {
                break
            }
        }
        return textAfter.substring(0, afterIdx)
    }

    private fun isClosingQuoteBeforeSpaceOrEnd(remainingAfter: String): Boolean {
        if (remainingAfter.isEmpty()) return false
        if (remainingAfter[0] !in CLOSING_QUOTES) return false
        val next = remainingAfter.getOrNull(1)
        return next == null || next.isWhitespace() || next in NO_TRAILING_SPACE_BEFORE
    }

    private fun isWordChar(text: String, index: Int): Boolean {
        val ch = text[index]
        if (ch.isLetter()) return true
        // Allow internal apostrophes (e.g., don't, I'm, geht's)
        if ((ch == '\'' || ch == '\u2019') && index > 0 && text[index - 1].isLetter()) {
            return true
        }
        return false
    }

    private val SENTENCE_ENDERS = charArrayOf('.', '!', '?', '\n')
    private val NO_LEADING_SPACE_AFTER = charArrayOf('(', '[', '{', '"', '\'', '„', '“', '«', '/', '-', '\n')
    private val NO_TRAILING_SPACE_BEFORE = charArrayOf('.', ',', '!', '?', ';', ':', ')', ']', '}')
    private val CLOSING_QUOTES = charArrayOf('"', '\'', '”', '“', '»')
    private const val MAX_STORED_BEFORE_CHARS = 512
}
