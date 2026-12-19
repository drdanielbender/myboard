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

import dev.patrickgold.florisboard.ime.nlp.SuggestionCandidate
import org.k3lp.runtime.K3Content

/**
 * Thin bridge interface decouples upstream `ImeController` from `NlpManager` and Myboard's
 * auto-commit/ML lifecycle logic, keeping upstream touchpoints minimal and JVM-testable.
 */
interface MyboardSuggestionBridge {
    /** Triggers suggestion generation for [content], or clears suggestions/KV cache if [isPrivate]. */
    fun onContentChanged(content: K3Content, isPrivate: Boolean)

    /** Called when entering a private/password field so suggestions and ML KV cache are flushed immediately. */
    fun onPrivateSessionEntered()

    /** Called on `handleFinishInputView()` to clear suggestions and arm the `:ml` idle unload timer. */
    fun onFinishInputView()

    /** Evaluates whether a word-terminating trigger (Space, punctuation, Enter) should auto-commit the top suggestion for [content]. */
    fun evaluateAutoCommit(content: K3Content, isPrivate: Boolean): AutoCommitDecision?

    /** Records an executed auto-commit so an immediate Backspace can revert it in 1 step. */
    fun recordAutoCommit(
        originalWord: String,
        committedWord: String,
        trailingSeparator: String,
        endCursorOffset: Int,
        candidate: SuggestionCandidate,
    )

    /** Consumes a pending 1-step backspace revert if [content] matches the post-auto-commit cursor. */
    fun consumeBackspaceRevert(content: K3Content): AutoCommitRevertTracker.RevertAction?

    /** Clears pending 1-step revert on non-backspace edits or cursor moves. */
    fun clearPendingRevert()

    /** Resets per-field auto-commit/revert session state. */
    fun resetAutoCommitSession()

    /** Notifies the active suggestion provider that [candidate] was accepted. */
    fun notifyCandidateAccepted(candidate: SuggestionCandidate, isPrivate: Boolean = false)

    /** Notifies the active suggestion provider that [candidate] was reverted. */
    fun notifyCandidateReverted(candidate: SuggestionCandidate, originalWord: String = "", isPrivate: Boolean = false)

    /** Records a deliberately committed verbatim word at a word boundary (when auto-commit did not replace it). */
    fun onWordCommitted(content: K3Content, isPrivate: Boolean) {}

    /** Records a single key tap's normalized coordinates for spatial touch-coordinate decoding (RAM-only). */
    fun onSpatialKeyTap(char: Char, normX: Float, normY: Float, geometry: SpatialKeyGeometry?, isPrivate: Boolean) {}

    /** Pops the last recorded spatial key tap on backspace. */
    fun onSpatialBackspace() {}

    /** Clears the active word's RAM-only spatial tap trace (on Space, cursor move, completion, or privacy). */
    fun clearSpatialTrace() {}
}

data class AutoCommitDecision(
    val originalWord: String,
    val committedWord: String,
    val candidate: SuggestionCandidate,
)
