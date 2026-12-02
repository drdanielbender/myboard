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
import dev.patrickgold.florisboard.ime.nlp.WordSuggestionCandidate
import dev.patrickgold.florisboard.ime.text.key.KeyVariation
import org.k3lp.runtime.K3Content
import java.util.Locale

enum class AutoCommitMode {
    OFF,
    HIGH_CONFIDENCE_FIXES,
    MOST_LIKELY_WORD,
}

/**
 * Manages word-boundary auto-commit gating (Space, sentence/clause punctuation, Enter)
 * and 1-step immediate backspace-to-revert.
 *
 * Safety invariants:
 * - Never auto-commits over a valid DE/EN word unless the candidate is a transformer-verified
 *   [MyboardWordSuggestionCandidate.isContextualRealWordOverride] (Bayesian noisy-channel gate).
 * - Requires both a high absolute confidence and a clear confidence margin over the runner-up.
 * - Restores the exact original typed text on immediate Backspace and suppresses re-auto-commit
 *   for that word for the remainder of the input session (in-memory only, never persisted to disk).
 */
class AutoCommitRevertTracker(
    private val minConfidence: Double = DEFAULT_MIN_CONFIDENCE,
    private val minMargin: Double = DEFAULT_MIN_MARGIN,
) {
    data class PendingRevert(
        val originalWord: String,
        val committedWord: String,
        val trailingSeparator: String,
        val endCursorOffset: Int,
        val candidate: SuggestionCandidate?,
    )

    data class RevertAction(
        val charsToDelete: Int,
        val restoreText: String,
        val revertedCandidate: SuggestionCandidate?,
    )

    private var pendingRevert: PendingRevert? = null
    private val suppressedOriginals = HashSet<String>()

    /**
     * Evaluates whether [candidates] contains a safe auto-commit replacement for [typedWord]
     * when a word-terminating separator (Space, punctuation, or Enter) is pressed under [mode].
     */
    fun selectAutoCommitCandidate(
        typedWord: String,
        candidates: List<SuggestionCandidate>,
        isTypedWordValidInDict: Boolean,
        autoCommitEnabled: Boolean,
        mode: AutoCommitMode = if (autoCommitEnabled) AutoCommitMode.HIGH_CONFIDENCE_FIXES else AutoCommitMode.OFF,
        precedingContext: String = "",
    ): SuggestionCandidate? {
        val effectiveMode = if (!autoCommitEnabled) AutoCommitMode.OFF else mode
        if (effectiveMode == AutoCommitMode.OFF) return null
        if (typedWord.length < 2) return null
        if (typedWord.any { it.isDigit() || it == '@' || it == '/' || it == '_' }) return null
        val prevChar = precedingContext.lastOrNull()
        if (prevChar != null && (prevChar.isDigit() || prevChar in ATTACHED_NON_WORD_PREFIXES)) return null
        if (typedWord.lowercase(Locale.ROOT) in suppressedOriginals) return null

        val top = candidates.firstOrNull() ?: return null
        if (top !is WordSuggestionCandidate && top !is MyboardWordSuggestionCandidate) return null
        val isVerifiedRealWordOverride = top is MyboardWordSuggestionCandidate &&
            top.isContextualRealWordOverride &&
            top.isEligibleForAutoCommit
        if (isTypedWordValidInDict && !isVerifiedRealWordOverride) return null

        val topText = top.text.toString()
        if (topText.isEmpty() || topText == typedWord) return null

        // Real-word overrides always require the strict confidence + runner-up margin gate,
        // even when MOST_LIKELY_WORD mode is enabled.
        val requireStrictGate = isVerifiedRealWordOverride || effectiveMode == AutoCommitMode.HIGH_CONFIDENCE_FIXES
        return if (requireStrictGate) {
            if (!top.isEligibleForAutoCommit) return null
            if (top.confidence < minConfidence) return null
            val runnerUp = candidates.drop(1).firstOrNull { cand ->
                val text = cand.text.toString()
                text != topText &&
                    cand.secondaryText?.toString() != VERBATIM_KEEP_LABEL &&
                    !(isVerifiedRealWordOverride && text == typedWord)
            }
            val margin = top.confidence - (runnerUp?.confidence ?: 0.0)
            if (margin < minMargin) return null
            top
        } else {
            // Accept top predicted word/completion for any non-valid typed word (min floor avoids pure noise).
            if (top.confidence < MOST_LIKELY_MIN_CONFIDENCE) return null
            top
        }
    }

    /**
     * Returns a copy of [candidates] where ONLY the exact candidate that would be auto-accepted
     * on Space/punctuation/Enter (if any) has `isEligibleForAutoCommit = true`, keeping the Smartbar
     * highlight 100% consistent with actual auto-commit behavior.
     */
    fun annotateHighlight(
        typedWord: String,
        candidates: List<SuggestionCandidate>,
        isTypedWordValidInDict: Boolean,
        mode: AutoCommitMode,
        precedingContext: String = "",
    ): List<SuggestionCandidate> {
        if (candidates.isEmpty()) return candidates
        val chosen = if (typedWord.isNotEmpty()) {
            selectAutoCommitCandidate(
                typedWord = typedWord,
                candidates = candidates,
                isTypedWordValidInDict = isTypedWordValidInDict,
                autoCommitEnabled = mode != AutoCommitMode.OFF,
                mode = mode,
                precedingContext = precedingContext,
            )
        } else {
            null
        }
        val annotated = candidates.map { cand ->
            when (cand) {
                is MyboardWordSuggestionCandidate -> {
                    val shouldHighlight = chosen != null && cand === chosen
                    if (cand.isEligibleForAutoCommit == shouldHighlight) {
                        cand
                    } else {
                        cand.copy(isEligibleForAutoCommit = shouldHighlight)
                    }
                }
                is WordSuggestionCandidate -> {
                    val shouldHighlight = chosen != null && cand === chosen
                    if (cand.isEligibleForAutoCommit == shouldHighlight) {
                        cand
                    } else {
                        cand.copy(isEligibleForAutoCommit = shouldHighlight)
                    }
                }
                else -> cand
            }
        }
        // When a candidate is highlighted for Space auto-commit, offer the user's exact typed word
        // right next to it with a "keep" label so tapping it keeps verbatim text and suppresses
        // re-auto-commit for this session (replacing any existing exact-match chip cleanly).
        if (chosen != null && typedWord.isNotEmpty()) {
            val verbatimChip = WordSuggestionCandidate(
                text = typedWord,
                secondaryText = VERBATIM_KEEP_LABEL,
                confidence = 0.0,
                isEligibleForAutoCommit = false,
                isEligibleForUserRemoval = false,
                sourceProvider = chosen.sourceProvider,
            )
            return buildList(annotated.size + 1) {
                add(annotated.first())
                add(verbatimChip)
                for (cand in annotated.drop(1)) {
                    if (cand.text.toString() != typedWord) {
                        add(cand)
                    }
                }
            }
        }
        return annotated
    }

    /**
     * Records a just-performed auto-commit so an immediate Backspace can revert it in 1 step.
     */
    fun recordAutoCommit(
        originalWord: String,
        committedWord: String,
        trailingSeparator: String,
        endCursorOffset: Int,
        candidate: SuggestionCandidate?,
    ) {
        pendingRevert = PendingRevert(
            originalWord = originalWord,
            committedWord = committedWord,
            trailingSeparator = trailingSeparator,
            endCursorOffset = endCursorOffset,
            candidate = candidate,
        )
    }

    /**
     * If a revert is pending and [content] matches the exact state immediately after auto-commit,
     * consumes the pending revert, suppresses [PendingRevert.originalWord] for this session, and
     * returns the [RevertAction] to execute. Otherwise clears the pending revert and returns null.
     */
    fun consumeRevert(content: K3Content): RevertAction? {
        val pending = pendingRevert ?: return null
        pendingRevert = null

        if (content.selection.isNotCollapsed()) return null
        if (content.selection.min != pending.endCursorOffset) return null
        val committedWithSep = pending.committedWord + pending.trailingSeparator
        if (!content.surroundingText.textBefore.endsWith(committedWithSep)) return null

        suppressedOriginals.add(pending.originalWord.lowercase(Locale.ROOT))
        return RevertAction(
            charsToDelete = committedWithSep.length,
            restoreText = pending.originalWord,
            revertedCandidate = pending.candidate,
        )
    }

    /**
     * Clears any pending 1-step revert (e.g. when the user continues typing or moves the cursor),
     * while keeping session-level word suppressions intact.
     */
    fun clearPendingRevert() {
        pendingRevert = null
    }

    /**
     * Returns true if [word] was reverted by the user in this session and should not be auto-committed again.
     */
    fun isSuppressed(word: String): Boolean {
        return word.lowercase(Locale.ROOT) in suppressedOriginals
    }

    fun suppressWord(word: String) {
        if (word.isNotBlank()) {
            suppressedOriginals.add(word.lowercase(Locale.ROOT))
        }
    }

    /**
     * Clears both pending revert and session suppressions (called on `startInputView` / `finishInputView`).
     */
    fun resetSession() {
        pendingRevert = null
        suppressedOriginals.clear()
    }

    companion object {
        const val DEFAULT_MIN_CONFIDENCE = 0.78
        const val DEFAULT_MIN_MARGIN = 0.10
        const val MOST_LIKELY_MIN_CONFIDENCE = 0.35
        const val VERBATIM_KEEP_LABEL = "keep"

        /**
         * Word- and sentence-terminating punctuation characters that should trigger auto-commit
         * consistently with Space. Intentionally excludes word-internal characters (`'`, `’`, `-`)
         * and URL/code/identifier symbols (`@`, `/`, `\`, `_`, `(`, `[`, `{`, `#`, etc.).
         */
        private const val WORD_TERMINATING_PUNCTUATION = ".,?!;:…‽)]}\"”\u201C»«"

        /**
         * Characters directly attached before a word that indicate a URL, domain/file extension,
         * email, path, identifier, or `:emoji:` shortcode rather than standalone prose.
         */
        private const val ATTACHED_NON_WORD_PREFIXES = "@/:_\\."

        /**
         * Returns true when emitting [text] should trigger word auto-commit before inserting [text].
         */
        fun isAutoCommitTrigger(
            text: String,
            keyVariation: KeyVariation = KeyVariation.NORMAL,
        ): Boolean {
            if (text.length != 1) return false
            val ch = text[0]
            return when (keyVariation) {
                KeyVariation.PASSWORD, KeyVariation.EMAIL_ADDRESS -> false
                KeyVariation.URI -> ch == ' '
                KeyVariation.NORMAL, KeyVariation.ALL -> {
                    ch == ' ' || ch == '\n' || ch in WORD_TERMINATING_PUNCTUATION
                }
            }
        }

        /**
         * Returns true when pressing an IME Enter editor action (e.g. Send, Done, Search) should
         * apply pending word auto-commit before performing the action.
         */
        fun isAutoCommitTriggerOnEnterAction(
            keyVariation: KeyVariation = KeyVariation.NORMAL,
        ): Boolean {
            return keyVariation == KeyVariation.NORMAL || keyVariation == KeyVariation.ALL
        }
    }
}
