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

package de.teamknowledge.myboard.ime

import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3SurroundingText
import org.k3lp.runtime.K3TextRange

/**
 * Snapshot of live editor text read from an `InputConnection`.
 *
 * On Android 12+ (API 31+), [selection] is populated directly from `SurroundingText.offset` +
 * `selectionStart`/`selectionEnd` when `offset >= 0`. On older APIs (or when `offset < 0`),
 * [selection] is `null` and [BackspaceReconciler] infers the cursor range conservatively.
 */
data class EditorTextSnapshot(
    val surroundingText: K3SurroundingText,
    val selection: K3TextRange?,
    val requestedBeforeChars: Int,
)

/**
 * Result of reconciling optimistic `k3lp` state against a live [EditorTextSnapshot].
 */
data class ReconciledEditorState(
    val selection: K3TextRange,
    val surroundingText: K3SurroundingText,
)

/**
 * Tracks an optimistic backspace edit awaiting confirmation from `onUpdateCursorAnchorInfo`.
 */
data class PendingBackspaceEdit(
    val generation: Long,
    val preContent: K3Content,
    val timestampMs: Long,
    val lastMatchingProbeMs: Long? = null,
)

/**
 * Tracks optimistic selections emitted to the `InputConnection` so `onUpdateCursorAnchorInfo`
 * callbacks can be deduplicated without retaining stale already-confirmed entries in front of
 * newer edits.
 *
 * Upstream `ExpectedContentQueue.popUntilOrNull` leaves a matched entry at index 0 forever;
 * when an editor (such as Firefox's `InlineAutocompleteEditText`) intercepts `deleteSurroundingText`
 * to dismiss inline autocomplete without moving the cursor, a subsequent `[N, N]` callback falsely
 * matches the stale `[N, N]` entry instead of resyncing against the pending `[N-1, N-1]` edit.
 */
class ExpectedSelectionTracker {
    private val pending = ArrayDeque<K3TextRange>()
    private var lastConfirmedSelection: K3TextRange? = null

    /** Records an optimistic selection emitted to the editor. */
    fun push(selection: K3TextRange) {
        pending.addLast(selection)
        lastConfirmedSelection = null
    }

    /** Records a selection confirmed directly by the editor (e.g. after `resetContent`). */
    fun confirm(selection: K3TextRange) {
        pending.clear()
        lastConfirmedSelection = selection
    }

    /** Returns true while at least one optimistic edit has not yet been confirmed by the editor. */
    fun hasPendingEdits(): Boolean = pending.isNotEmpty()

    /**
     * Returns `true` if [newSelection] is an expected/duplicate callback that should be skipped:
     * - When [pending] is non-empty, consumes entries up to and including the first match. If no
     *   entry matches, clears [pending] and returns `false` so the caller resyncs from the editor.
     * - When [pending] is empty, returns `true` only if [newSelection] equals
     *   [lastConfirmedSelection] (deduplicating matrix/scroll-only `CursorAnchorInfo` updates).
     */
    fun consumeIfExpected(newSelection: K3TextRange): Boolean {
        if (pending.isEmpty()) {
            return lastConfirmedSelection == newSelection
        }
        while (pending.isNotEmpty()) {
            val head = pending.removeFirst()
            if (head == newSelection) {
                lastConfirmedSelection = newSelection
                return true
            }
        }
        lastConfirmedSelection = null
        return false
    }

    fun clear() {
        pending.clear()
        lastConfirmedSelection = null
    }
}

/**
 * Pure decision & reconciliation helper for `keyboard3` backspace desyncs.
 *
 * Inline-autocomplete editors (e.g. Firefox `InlineAutocompleteEditText`, Chromium `UrlBar`)
 * intercept `InputConnection.deleteSurroundingText(1, 0)` to strip the inline autocomplete suffix
 * without deleting `textBefore` and without moving the cursor. Because `CursorAnchorInfo` often
 * does not change at all in that case, `k3lp`'s optimistic `state.content` decrements to
 * `[N-1, N-1]` (or `[0, 0]` with empty `textBefore`) while the real editor stays at `[N, N]`,
 * causing the next Backspace to stall completely.
 */
object BackspaceReconciler {
    /** Delay before verifying an unconfirmed backspace edit (well past a 16ms Compose frame). */
    const val DEFERRED_RECONCILE_DELAY_MS = 60L

    /**
     * Minimum age of an unconfirmed non-empty backspace before synchronously probing the editor
     * on the next Backspace, avoiding stale reads from Jetpack Compose `RecordingInputConnection`
     * before its next frame commit.
     */
    const val SYNC_PROBE_MIN_ELAPSED_MS = 35L

    /**
     * Returns `true` if [selection] has valid non-negative endpoints.
     *
     * Android's `CursorAnchorInfo` reports `(-1, -1)` when no selection info is available (e.g.
     * during initial focus/layout transitions). Feeding negative indices into `resetContent`
     * creates an invalid `K3Content` where `selection.min < textBefore.length`.
     */
    fun isValidSelection(selection: K3TextRange): Boolean {
        return selection.start >= 0 && selection.end >= 0
    }

    /**
     * Returns `true` if [content] violates the fundamental `K3Content` invariant that the cursor
     * start must be non-negative and at least as large as `surroundingText.textBefore.length`.
     */
    fun hasInconsistentState(content: K3Content): Boolean {
        return !isValidSelection(content.selection) ||
            content.selection.min < content.surroundingText.textBefore.length
    }

    /**
     * Resolves an asynchronous `handleUpdateSelection` callback against a live [EditorTextSnapshot].
     *
     * On API 31+ (`snapshot.selection != null`), `InputConnection.getSurroundingText` returns the
     * selection and surrounding text atomically in one IPC call, preventing a stale async
     * `CursorAnchorInfo` selection (such as `[0, 0]` right when Firefox's URL bar focuses) from
     * being paired with newly populated `textBefore` (which would violate `selection.min >=
     * textBefore.length` and cause `k3lp` / `MinimalTextEdit` to duplicate `textBefore` on
     * Backspace). On older APIs (`snapshot.selection == null`), repairs any inconsistent selection.
     */
    fun resolveSelectionUpdate(
        reportedSelection: K3TextRange,
        snapshot: EditorTextSnapshot?,
    ): ReconciledEditorState {
        if (snapshot == null) {
            val safeSelection = if (isValidSelection(reportedSelection)) {
                reportedSelection
            } else {
                K3TextRange.Zero
            }
            return ReconciledEditorState(
                selection = safeSelection,
                surroundingText = K3SurroundingText.Empty,
            )
        }
        if (snapshot.selection != null) {
            val sanitized = BackspaceContextHelper.sanitizeRefreshedSurrounding(
                selection = snapshot.selection,
                surrounding = snapshot.surroundingText,
            )
            return ReconciledEditorState(
                selection = snapshot.selection,
                surroundingText = sanitized,
            )
        }
        return sanitizeEditorState(
            selection = reportedSelection,
            surroundingText = snapshot.surroundingText,
            requestedBeforeChars = snapshot.requestedBeforeChars,
        )
    }

    /**
     * Ensures `(selection, surroundingText)` satisfies `selection.min >= 0` and
     * `selection.min >= surroundingText.textBefore.length`, inferring a consistent range from
     * [surroundingText] if [selection] is negative or stale.
     */
    fun sanitizeEditorState(
        selection: K3TextRange,
        surroundingText: K3SurroundingText,
        requestedBeforeChars: Int,
    ): ReconciledEditorState {
        val textBeforeLen = surroundingText.textBefore.length
        val safeSelection = if (
            !isValidSelection(selection) ||
            selection.min < textBeforeLen ||
            (selection.isCollapsed() && surroundingText.textSelected.isNotEmpty())
        ) {
            val start = if (textBeforeLen < requestedBeforeChars) {
                textBeforeLen
            } else {
                maxOf(selection.min.coerceAtLeast(0), textBeforeLen)
            }
            K3TextRange(start, start + surroundingText.textSelected.length)
        } else {
            selection
        }
        val sanitized = BackspaceContextHelper.sanitizeRefreshedSurrounding(
            selection = safeSelection,
            surrounding = surroundingText,
        )
        return ReconciledEditorState(
            selection = safeSelection,
            surroundingText = sanitized,
        )
    }

    /**
     * Returns `true` when `emitBackspace()` should probe the live editor before invoking
     * `super.emitBackspace()`.
     */
    fun shouldReconcileBeforeBackspace(
        currentContent: K3Content,
        pendingBackspace: PendingBackspaceEdit?,
        hasPendingEdits: Boolean,
        nowMs: Long,
    ): Boolean {
        // Never allow k3lp to compute a backspace edit range from an inconsistent state where
        // selection.min < textBefore.length (or negative indices).
        if (hasInconsistentState(currentContent)) {
            return true
        }
        // If k3lp thinks the cursor is collapsed with no textBefore, super.emitBackspace() would
        // be a silent no-op — always verify the live editor first so backspace never stalls.
        if (currentContent.selection.isCollapsed() && currentContent.surroundingText.textBefore.isEmpty()) {
            return true
        }
        if (BackspaceContextHelper.needsContextRefresh(currentContent)) return true
        // If a previous backspace edit is still unconfirmed after a Compose frame window, probe
        // before applying the next backspace so multi-char prefixes stay in sync too.
        if (pendingBackspace != null &&
            hasPendingEdits &&
            nowMs - pendingBackspace.timestampMs >= SYNC_PROBE_MIN_ELAPSED_MS
        ) {
            val lastMatch = pendingBackspace.lastMatchingProbeMs
            return lastMatch == null || nowMs - lastMatch >= DEFERRED_RECONCILE_DELAY_MS
        }
        return false
    }

    /**
     * Compares [currentContent] against [snapshot] read from the live `InputConnection`.
     *
     * Returns a [ReconciledEditorState] if the live editor diverged from [currentContent] (e.g.,
     * because the editor intercepted `deleteSurroundingText` to clear inline autocomplete) or if
     * the matching snapshot replenishes a depleted buffer. Otherwise returns `null`.
     */
    fun reconcile(
        currentContent: K3Content,
        preBackspaceContent: K3Content?,
        snapshot: EditorTextSnapshot,
    ): ReconciledEditorState? {
        if (snapshot.selection != null) {
            val sanitized = BackspaceContextHelper.sanitizeRefreshedSurrounding(
                selection = snapshot.selection,
                surrounding = snapshot.surroundingText,
            )
            if (snapshot.selection == currentContent.selection &&
                textMatchesExpected(currentContent, sanitized)
            ) {
                return refillFromMatchingSnapshot(currentContent, sanitized)
            }
            return ReconciledEditorState(
                selection = snapshot.selection,
                surroundingText = sanitized,
            )
        }

        // Fallback when absolute selection offset is unavailable (API 26–30 or offset == -1).
        if (!hasInconsistentState(currentContent) &&
            snapshot.surroundingText.textBefore.length <= currentContent.selection.min &&
            textMatchesExpected(currentContent, snapshot.surroundingText)
        ) {
            val sanitized = BackspaceContextHelper.sanitizeRefreshedSurrounding(
                selection = currentContent.selection,
                surrounding = snapshot.surroundingText,
            )
            return refillFromMatchingSnapshot(currentContent, sanitized)
        }

        val inferredSelection = inferSelectionWithoutOffset(
            currentContent = currentContent,
            preBackspaceContent = preBackspaceContent,
            snapshot = snapshot,
        )
        val sanitized = BackspaceContextHelper.sanitizeRefreshedSurrounding(
            selection = inferredSelection,
            surrounding = snapshot.surroundingText,
        )
        return ReconciledEditorState(
            selection = inferredSelection,
            surroundingText = sanitized,
        )
    }

    private fun refillFromMatchingSnapshot(
        content: K3Content,
        surrounding: K3SurroundingText,
    ): ReconciledEditorState? {
        if (!BackspaceContextHelper.needsContextRefresh(content)) return null
        val cachedLength = content.surroundingText.textBefore.length
        val refreshedLength = surrounding.textBefore.length
        if (refreshedLength <= cachedLength) return null
        if (cachedLength > 0 && refreshedLength < BackspaceContextHelper.MIN_TEXT_BEFORE_LENGTH &&
            refreshedLength != content.selection.min
        ) return null
        return ReconciledEditorState(content.selection, surrounding)
    }

    private fun textMatchesExpected(
        expected: K3Content,
        actual: K3SurroundingText,
    ): Boolean {
        if (actual.textSelected != expected.surroundingText.textSelected) {
            return false
        }
        val expectedBefore = expected.surroundingText.textBefore
        if (actual.textBefore == expectedBefore) {
            return true
        }
        // When expected.offset > 0, a fresh getTextBeforeCursor(N) window may include extra prefix
        // characters on the left while still ending with the exact expected textBefore.
        return expected.offset > 0 &&
            actual.textBefore.length > expectedBefore.length &&
            actual.textBefore.endsWith(expectedBefore)
    }

    private fun inferSelectionWithoutOffset(
        currentContent: K3Content,
        preBackspaceContent: K3Content?,
        snapshot: EditorTextSnapshot,
    ): K3TextRange {
        val actualBefore = snapshot.surroundingText.textBefore
        val actualSelected = snapshot.surroundingText.textSelected

        if (preBackspaceContent != null &&
            !hasInconsistentState(preBackspaceContent) &&
            actualSelected == preBackspaceContent.surroundingText.textSelected &&
            (actualBefore == preBackspaceContent.surroundingText.textBefore ||
                (preBackspaceContent.offset > 0 &&
                    actualBefore.length >= preBackspaceContent.surroundingText.textBefore.length &&
                    actualBefore.endsWith(preBackspaceContent.surroundingText.textBefore)))
        ) {
            return preBackspaceContent.selection
        }

        val start = if (actualBefore.length < snapshot.requestedBeforeChars) {
            actualBefore.length
        } else {
            maxOf(currentContent.selection.min.coerceAtLeast(0), actualBefore.length)
        }
        return K3TextRange(start, start + actualSelected.length)
    }
}
