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

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.isOutOfBounds
import androidx.compose.ui.unit.dp
import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3SurroundingText
import org.k3lp.runtime.K3TextRange

/**
 * Isolated myboard helper to prevent `keyboard3` backspace from stalling when `textBefore`
 * runs out while `offset > 0` (e.g., after deleting 20/50 chars without a non-deduplicated
 * cursor update), and to avoid mid-surrogate-pair truncation at the start of a refreshed window.
 */
object BackspaceContextHelper {
    /**
     * Minimum UTF-16 characters to keep in `textBefore` when `offset > 0` so even the longest
     * Unicode ZWJ/tag emoji cluster before the cursor is always fully present for `k3lp`.
     */
    const val MIN_TEXT_BEFORE_LENGTH = 24

    fun needsContextRefresh(
        content: K3Content,
        minTextBeforeLength: Int = MIN_TEXT_BEFORE_LENGTH,
    ): Boolean {
        return content.selection.isCollapsed() &&
            content.offset > 0 &&
            content.surroundingText.textBefore.length < minTextBeforeLength
    }

    /**
     * If `getTextBeforeCursor(N)` truncated in the middle of a UTF-16 surrogate pair, drops the
     * leading orphan low surrogate so `offset` aligns cleanly to a code-point boundary.
     */
    fun sanitizeRefreshedSurrounding(
        selection: K3TextRange,
        surrounding: K3SurroundingText,
    ): K3SurroundingText {
        val textBefore = surrounding.textBefore
        if (textBefore.isNotEmpty() &&
            textBefore[0].isLowSurrogate() &&
            selection.min > textBefore.length
        ) {
            return surrounding.copy(textBefore = textBefore.substring(1))
        }
        return surrounding
    }
}

/**
 * Like Compose's `waitForUpOrCancellation()`, but uses a generous out-of-bounds touch tolerance
 * so quick taps on compact bottom-row buttons (e.g., emoji picker Backspace) are not silently
 * cancelled by slight thumb drift.
 */
internal suspend fun AwaitPointerEventScope.awaitUpOrCancellationWithTolerance(): PointerInputChange? {
    val slopPx = 24.dp.toPx()
    val tolerance = Size(slopPx, slopPx)
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Main)
        if (event.changes.all { it.changedToUp() }) {
            return event.changes[0]
        }
        if (event.changes.any { it.isConsumed || it.isOutOfBounds(size, tolerance) }) {
            return null
        }
        val consumeCheck = awaitPointerEvent(PointerEventPass.Final)
        if (consumeCheck.changes.any { it.isConsumed }) {
            return null
        }
    }
}
