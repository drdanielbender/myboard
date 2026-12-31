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

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.k3lp.lib.text.asK3String
import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3SurroundingText
import org.k3lp.runtime.K3TextRange

class BackspaceSyncGuardTest : FunSpec({
    fun content(
        textBefore: String,
        cursor: Int,
        selectionEnd: Int = cursor,
        textSelected: String = "",
        textAfter: String = "",
    ): K3Content {
        return K3Content(
            selection = K3TextRange(cursor, selectionEnd),
            composition = null,
            surroundingText = K3SurroundingText(
                textBefore = textBefore,
                textSelected = textSelected,
                textAfter = textAfter,
            ),
            inputContext = textBefore.asK3String(),
        )
    }

    context("ExpectedSelectionTracker") {
        test("deduplicates confirmed selection and subsequent idle scroll callbacks") {
            val tracker = ExpectedSelectionTracker()
            tracker.push(K3TextRange(1, 1))
            tracker.hasPendingEdits() shouldBe true

            tracker.consumeIfExpected(K3TextRange(1, 1)) shouldBe true
            tracker.hasPendingEdits() shouldBe false

            // Matrix/scroll-only CursorAnchorInfo with unchanged selection stays deduplicated
            tracker.consumeIfExpected(K3TextRange(1, 1)) shouldBe true
            // Any external move still triggers resync
            tracker.consumeIfExpected(K3TextRange(0, 0)) shouldBe false
        }

        test("does not match stale already-confirmed selection after a newer backspace is pushed") {
            val tracker = ExpectedSelectionTracker()
            // Type "g" -> [1, 1] confirmed by Firefox
            tracker.push(K3TextRange(1, 1))
            tracker.consumeIfExpected(K3TextRange(1, 1)) shouldBe true

            // Backspace #1 optimistically expects [0, 0]
            tracker.push(K3TextRange(0, 0))
            tracker.hasPendingEdits() shouldBe true

            // Firefox removes inline autocomplete and reports cursor still at [1, 1]
            tracker.consumeIfExpected(K3TextRange(1, 1)) shouldBe false
            tracker.hasPendingEdits() shouldBe false
        }

        test("keeps pending backspace unconfirmed if earlier typing callback arrives afterward") {
            val tracker = ExpectedSelectionTracker()
            // Type "g" then press Backspace before [1, 1] callback arrives
            tracker.push(K3TextRange(1, 1))
            tracker.push(K3TextRange(0, 0))

            // Callback from typing "g" arrives and consumes [1, 1], leaving [0, 0] still pending
            tracker.consumeIfExpected(K3TextRange(1, 1)) shouldBe true
            tracker.hasPendingEdits() shouldBe true

            // A second [1, 1] (from Firefox rejecting backspace) fails to match [0, 0] -> resync
            tracker.consumeIfExpected(K3TextRange(1, 1)) shouldBe false
            tracker.hasPendingEdits() shouldBe false
        }

        test("handles coalesced multi-keystroke selection updates") {
            val tracker = ExpectedSelectionTracker()
            tracker.push(K3TextRange(1, 1))
            tracker.push(K3TextRange(2, 2))
            tracker.push(K3TextRange(3, 3))

            tracker.consumeIfExpected(K3TextRange(1, 1)) shouldBe true
            tracker.hasPendingEdits() shouldBe true

            // Android coalesces [2, 2] and [3, 3] into a single [3, 3] update
            tracker.consumeIfExpected(K3TextRange(3, 3)) shouldBe true
            tracker.hasPendingEdits() shouldBe false
        }

        test("confirm clears pending edits and deduplicates subsequent identical callbacks") {
            val tracker = ExpectedSelectionTracker()
            tracker.push(K3TextRange(0, 0))
            tracker.confirm(K3TextRange(1, 1))

            tracker.hasPendingEdits() shouldBe false
            tracker.consumeIfExpected(K3TextRange(1, 1)) shouldBe true
            tracker.consumeIfExpected(K3TextRange(0, 0)) shouldBe false
        }
    }

    context("BackspaceReconciler.shouldReconcileBeforeBackspace") {
        test("is always true when cursor is collapsed with empty textBefore even at [0, 0]") {
            BackspaceReconciler.shouldReconcileBeforeBackspace(
                currentContent = content(textBefore = "", cursor = 0),
                pendingBackspace = null,
                hasPendingEdits = false,
                nowMs = 1000L,
            ) shouldBe true
        }

        test("is true when a prior backspace is still unconfirmed past the Compose frame guard") {
            val pending = PendingBackspaceEdit(
                generation = 1L,
                preContent = content(textBefore = "go", cursor = 2),
                timestampMs = 1000L,
            )
            BackspaceReconciler.shouldReconcileBeforeBackspace(
                currentContent = content(textBefore = "g", cursor = 1),
                pendingBackspace = pending,
                hasPendingEdits = true,
                nowMs = 1000L + BackspaceReconciler.SYNC_PROBE_MIN_ELAPSED_MS,
            ) shouldBe true
        }

        test("is false while a prior non-empty backspace is still within the Compose frame guard") {
            val pending = PendingBackspaceEdit(
                generation = 1L,
                preContent = content(textBefore = "go", cursor = 2),
                timestampMs = 1000L,
            )
            BackspaceReconciler.shouldReconcileBeforeBackspace(
                currentContent = content(textBefore = "g", cursor = 1),
                pendingBackspace = pending,
                hasPendingEdits = true,
                nowMs = 1000L + BackspaceReconciler.SYNC_PROBE_MIN_ELAPSED_MS - 1L,
            ) shouldBe false
        }

        test("is false when prior backspace was already confirmed and textBefore is non-empty") {
            val pending = PendingBackspaceEdit(
                generation = 1L,
                preContent = content(textBefore = "go", cursor = 2),
                timestampMs = 1000L,
            )
            BackspaceReconciler.shouldReconcileBeforeBackspace(
                currentContent = content(textBefore = "g", cursor = 1),
                pendingBackspace = pending,
                hasPendingEdits = false,
                nowMs = 2000L,
            ) shouldBe false
        }

        test("a recent matching probe is reused across repeated Backspace until its window expires") {
            val regularText = "A long cached text before the cursor"
            val pending = PendingBackspaceEdit(
                generation = 2L,
                preContent = content(textBefore = regularText + "x", cursor = regularText.length + 1),
                timestampMs = 1000L,
                lastMatchingProbeMs = 999L,
            )
            val current = content(textBefore = regularText, cursor = regularText.length)

            BackspaceReconciler.shouldReconcileBeforeBackspace(current, pending, true, 1050L) shouldBe false
            BackspaceReconciler.shouldReconcileBeforeBackspace(current, pending, true, 1060L) shouldBe true
        }

        test("a depleted buffer still refreshes immediately after a matching probe") {
            val pending = PendingBackspaceEdit(
                generation = 2L,
                preContent = content(textBefore = "abcdefx", cursor = 50),
                timestampMs = 1000L,
                lastMatchingProbeMs = 999L,
            )
            val depleted = content(textBefore = "abcdef", cursor = 49)

            BackspaceReconciler.shouldReconcileBeforeBackspace(depleted, pending, true, 1010L) shouldBe true
        }
    }

    context("BackspaceReconciler.reconcile") {
        test("recovers single char left behind when Firefox strips inline autocomplete (API 31+)") {
            val pre = content(textBefore = "g", cursor = 1)
            val optimisticAfterBs1 = content(textBefore = "", cursor = 0)
            val snapshot = EditorTextSnapshot(
                surroundingText = K3SurroundingText(textBefore = "g"),
                selection = K3TextRange(1, 1),
                requestedBeforeChars = 384,
            )

            BackspaceReconciler.reconcile(optimisticAfterBs1, pre, snapshot) shouldBe ReconciledEditorState(
                selection = K3TextRange(1, 1),
                surroundingText = K3SurroundingText(textBefore = "g"),
            )
        }

        test("recovers multi-char prefix when Firefox strips inline autocomplete (API 31+)") {
            val pre = content(textBefore = "go", cursor = 2)
            val optimisticAfterBs1 = content(textBefore = "g", cursor = 1)
            val snapshot = EditorTextSnapshot(
                surroundingText = K3SurroundingText(textBefore = "go"),
                selection = K3TextRange(2, 2),
                requestedBeforeChars = 384,
            )

            BackspaceReconciler.reconcile(optimisticAfterBs1, pre, snapshot) shouldBe ReconciledEditorState(
                selection = K3TextRange(2, 2),
                surroundingText = K3SurroundingText(textBefore = "go"),
            )
        }

        test("recovers preBackspace selection when API < 31 snapshot has no offset") {
            val pre = content(textBefore = "abc", cursor = 103) // offset = 100
            val optimisticAfterBs1 = content(textBefore = "ab", cursor = 102)
            val snapshot = EditorTextSnapshot(
                surroundingText = K3SurroundingText(textBefore = "xyzabc"),
                selection = null,
                requestedBeforeChars = 384,
            )

            BackspaceReconciler.reconcile(optimisticAfterBs1, pre, snapshot) shouldBe ReconciledEditorState(
                selection = K3TextRange(103, 103),
                surroundingText = K3SurroundingText(textBefore = "xyzabc"),
            )
        }

        test("infers exact cursor from short textBefore without preContent (empty-buffer recovery)") {
            val optimistic = content(textBefore = "", cursor = 0)
            val snapshot = EditorTextSnapshot(
                surroundingText = K3SurroundingText(textBefore = "g"),
                selection = null,
                requestedBeforeChars = 384,
            )

            BackspaceReconciler.reconcile(optimistic, preBackspaceContent = null, snapshot) shouldBe
                ReconciledEditorState(
                    selection = K3TextRange(1, 1),
                    surroundingText = K3SurroundingText(textBefore = "g"),
                )
        }

        test("returns null when live editor matches expected post-backspace state") {
            val pre = content(textBefore = "go", cursor = 2)
            val optimisticAfterBs1 = content(textBefore = "g", cursor = 1)
            val snapshot = EditorTextSnapshot(
                surroundingText = K3SurroundingText(textBefore = "g"),
                selection = K3TextRange(1, 1),
                requestedBeforeChars = 384,
            )

            BackspaceReconciler.reconcile(optimisticAfterBs1, pre, snapshot) shouldBe null
        }

        test("returns null when genuinely empty editor matches [0, 0]") {
            val empty = content(textBefore = "", cursor = 0)
            val snapshot = EditorTextSnapshot(
                surroundingText = K3SurroundingText.Empty,
                selection = K3TextRange(0, 0),
                requestedBeforeChars = 384,
            )

            BackspaceReconciler.reconcile(empty, preBackspaceContent = null, snapshot) shouldBe null
        }

        test("returns null when offset > 0 refreshed window includes extra prefix chars matching expected suffix") {
            val pre = content(textBefore = "bcde", cursor = 504)
            val optimisticAfterBs1 = content(textBefore = "bcd", cursor = 503)
            val snapshot = EditorTextSnapshot(
                surroundingText = K3SurroundingText(textBefore = "abcd"),
                selection = K3TextRange(503, 503),
                requestedBeforeChars = 384,
            )

            BackspaceReconciler.reconcile(optimisticAfterBs1, pre, snapshot) shouldBe null
        }

        for ((description, cachedBefore) in listOf("low" to "suffix", "empty" to "")) {
            test("a matching reconciliation snapshot replenishes a $description buffer in the same read") {
                val liveBefore = "A longer editor context ending in a suffix"
                val beforeDelete = content(
                    textBefore = cachedBefore + "x",
                    cursor = liveBefore.length + 1,
                )
                val afterDelete = content(textBefore = cachedBefore, cursor = liveBefore.length)
                val snapshot = EditorTextSnapshot(
                    surroundingText = K3SurroundingText(textBefore = liveBefore),
                    selection = afterDelete.selection,
                    requestedBeforeChars = 384,
                )

                BackspaceContextHelper.needsContextRefresh(afterDelete) shouldBe true
                BackspaceReconciler.reconcile(afterDelete, beforeDelete, snapshot) shouldBe ReconciledEditorState(
                    selection = afterDelete.selection,
                    surroundingText = snapshot.surroundingText,
                )
            }
        }

        test("sanitizes leading orphan low surrogate on reconciled snapshot") {
            val emoji = "😀"
            val optimistic = content(textBefore = "", cursor = 0)
            val snapshot = EditorTextSnapshot(
                surroundingText = K3SurroundingText(textBefore = "${emoji[1]}abc"),
                selection = K3TextRange(53, 53),
                requestedBeforeChars = 384,
            )

            BackspaceReconciler.reconcile(optimistic, preBackspaceContent = null, snapshot) shouldBe
                ReconciledEditorState(
                    selection = K3TextRange(53, 53),
                    surroundingText = K3SurroundingText(textBefore = "abc"),
                )
        }

        test("repairs inconsistent selection.min < textBefore.length even when API < 31 snapshot matches textBefore") {
            val corrupt = content(textBefore = "this is", cursor = 0)
            val snapshot = EditorTextSnapshot(
                surroundingText = K3SurroundingText(textBefore = "this is"),
                selection = null,
                requestedBeforeChars = 384,
            )

            BackspaceReconciler.reconcile(corrupt, preBackspaceContent = null, snapshot) shouldBe
                ReconciledEditorState(
                    selection = K3TextRange(7, 7),
                    surroundingText = K3SurroundingText(textBefore = "this is"),
                )
        }
    }

    context("BackspaceReconciler selection & state sanitization") {
        test("isValidSelection rejects negative CursorAnchorInfo indices") {
            BackspaceReconciler.isValidSelection(K3TextRange(-1, -1)) shouldBe false
            BackspaceReconciler.isValidSelection(K3TextRange(-1, 3)) shouldBe false
            BackspaceReconciler.isValidSelection(K3TextRange(0, 0)) shouldBe true
            BackspaceReconciler.isValidSelection(K3TextRange(0, 7)) shouldBe true
        }

        test("shouldReconcileBeforeBackspace is true when selection.min < textBefore.length or negative") {
            BackspaceReconciler.shouldReconcileBeforeBackspace(
                currentContent = content(textBefore = "this is", cursor = 0),
                pendingBackspace = null,
                hasPendingEdits = false,
                nowMs = 1000L,
            ) shouldBe true

            BackspaceReconciler.shouldReconcileBeforeBackspace(
                currentContent = content(textBefore = "this is", cursor = -1),
                pendingBackspace = null,
                hasPendingEdits = false,
                nowMs = 1000L,
            ) shouldBe true
        }

        test("resolveSelectionUpdate uses atomic API 31+ snapshot selection when CursorAnchorInfo is stale") {
            // Firefox URL bar reported stale [0, 0] while atomic getSurroundingText sees "this is|" at [7, 7]
            val snapshot = EditorTextSnapshot(
                surroundingText = K3SurroundingText(textBefore = "this is"),
                selection = K3TextRange(7, 7),
                requestedBeforeChars = 384,
            )

            BackspaceReconciler.resolveSelectionUpdate(
                reportedSelection = K3TextRange(0, 0),
                snapshot = snapshot,
            ) shouldBe ReconciledEditorState(
                selection = K3TextRange(7, 7),
                surroundingText = K3SurroundingText(textBefore = "this is"),
            )
        }

        test("resolveSelectionUpdate repairs stale [0, 0] selection against textBefore on API < 31") {
            val snapshot = EditorTextSnapshot(
                surroundingText = K3SurroundingText(textBefore = "this is"),
                selection = null,
                requestedBeforeChars = 384,
            )

            BackspaceReconciler.resolveSelectionUpdate(
                reportedSelection = K3TextRange(0, 0),
                snapshot = snapshot,
            ) shouldBe ReconciledEditorState(
                selection = K3TextRange(7, 7),
                surroundingText = K3SurroundingText(textBefore = "this is"),
            )
        }

        test("sanitizeEditorState repairs collapsed [0, 0] paired with non-empty selected text") {
            BackspaceReconciler.sanitizeEditorState(
                selection = K3TextRange(0, 0),
                surroundingText = K3SurroundingText(textSelected = "this is"),
                requestedBeforeChars = 384,
            ) shouldBe ReconciledEditorState(
                selection = K3TextRange(0, 7),
                surroundingText = K3SurroundingText(textSelected = "this is"),
            )
        }

        test("sanitizeEditorState preserves valid offset > 0 selection without shrinking") {
            BackspaceReconciler.sanitizeEditorState(
                selection = K3TextRange(500, 500),
                surroundingText = K3SurroundingText(textBefore = "this is"),
                requestedBeforeChars = 384,
            ) shouldBe ReconciledEditorState(
                selection = K3TextRange(500, 500),
                surroundingText = K3SurroundingText(textBefore = "this is"),
            )
        }
    }
})
