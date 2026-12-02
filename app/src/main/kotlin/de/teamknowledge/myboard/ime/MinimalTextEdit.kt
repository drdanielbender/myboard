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

import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3TextRange
import kotlin.math.min

/**
 * Minimal editor operation derived from a full-prefix `k3lp` [replaceText] call.
 *
 * Temporary workaround until upstream `k3lp` exposes `insertAtSelection` / `deleteAroundSelection`
 * (see `ImeEditor.replaceText` TODO). Avoiding full-prefix rewrites prevents AOSP
 * `SpannableStringBuilder` from stretching `SPAN_EXCLUSIVE_EXCLUSIVE` `ReplacementSpan` /
 * `ImageSpan` emoji spans across newly appended emojis.
 */
sealed interface MinimalTextEdit {
    /** Pure insertion at the current collapsed cursor position. */
    data class InsertAtCursor(val text: String) : MinimalTextEdit

    /** Pure deletion of [charsBefore] UTF-16 code units immediately before the collapsed cursor. */
    data class DeleteBeforeCursor(val charsBefore: Int) : MinimalTextEdit

    /** Replace the exact UTF-16 range `[start, endExclusive)` with [text]. */
    data class ReplaceRange(
        val start: Int,
        val endExclusive: Int,
        val text: String,
    ) : MinimalTextEdit

    /** Content unchanged; only selection (if changed) and composition need updating. */
    data class NoOp(val updateSelection: Boolean) : MinimalTextEdit
}

object MinimalTextEditPlanner {
    fun plan(
        previousContent: K3Content?,
        range: IntRange,
        text: String,
        newSelection: K3TextRange,
    ): MinimalTextEdit {
        val rangeStart = range.first
        val rangeEndExclusive = range.last + 1

        if (previousContent == null || previousContent.selection.isNotCollapsed()) {
            return MinimalTextEdit.ReplaceRange(rangeStart, rangeEndExclusive, text)
        }

        val prevCursor = previousContent.selection.min
        val oldText = previousContent.surroundingText.textBefore

        // Only optimize when the requested range matches the exact tracked textBefore prefix.
        if (rangeStart < 0 ||
            rangeEndExclusive < rangeStart ||
            rangeStart != previousContent.offset ||
            rangeEndExclusive != prevCursor ||
            rangeEndExclusive - rangeStart != oldText.length
        ) {
            return MinimalTextEdit.ReplaceRange(rangeStart, rangeEndExclusive, text)
        }

        // Trim common UTF-16 prefix without splitting surrogate pairs.
        val maxPrefix = min(oldText.length, text.length)
        var prefix = 0
        while (prefix < maxPrefix && oldText[prefix] == text[prefix]) {
            prefix++
        }
        if (prefix > 0 && oldText[prefix - 1].isHighSurrogate()) {
            prefix--
        }

        // Trim common UTF-16 suffix (non-overlapping with prefix) without splitting surrogate pairs.
        val maxSuffix = min(oldText.length - prefix, text.length - prefix)
        var suffix = 0
        while (suffix < maxSuffix &&
            oldText[oldText.length - 1 - suffix] == text[text.length - 1 - suffix]
        ) {
            suffix++
        }
        if (suffix > 0 && oldText[oldText.length - suffix].isLowSurrogate()) {
            suffix--
        }

        val diffStart = rangeStart + prefix
        val diffEndExclusive = rangeEndExclusive - suffix
        val diffText = text.substring(prefix, text.length - suffix)

        if (diffStart == diffEndExclusive && diffText.isEmpty()) {
            return MinimalTextEdit.NoOp(updateSelection = newSelection != previousContent.selection)
        }

        if (diffStart == diffEndExclusive &&
            diffStart == prevCursor &&
            newSelection.isCollapsed() &&
            newSelection.start == prevCursor + diffText.length
        ) {
            return MinimalTextEdit.InsertAtCursor(diffText)
        }

        if (diffText.isEmpty() &&
            diffEndExclusive == prevCursor &&
            diffEndExclusive > diffStart &&
            newSelection.isCollapsed() &&
            newSelection.start == diffStart
        ) {
            return MinimalTextEdit.DeleteBeforeCursor(diffEndExclusive - diffStart)
        }

        return MinimalTextEdit.ReplaceRange(diffStart, diffEndExclusive, diffText)
    }
}
