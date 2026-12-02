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

import dev.patrickgold.florisboard.ime.media.emoji.Emoji
import dev.patrickgold.florisboard.ime.nlp.EmojiSuggestionCandidate
import dev.patrickgold.florisboard.ime.nlp.WordSuggestionCandidate
import dev.patrickgold.florisboard.ime.text.key.KeyVariation
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.k3lp.lib.text.asK3String
import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3SurroundingText
import org.k3lp.runtime.K3TextRange

class AutoCommitRevertTrackerTest : FunSpec({
    fun contentOf(textBefore: String, cursor: Int = textBefore.length): K3Content {
        return K3Content(
            selection = K3TextRange(cursor),
            composition = null,
            surroundingText = K3SurroundingText(textBefore = textBefore),
            inputContext = textBefore.asK3String(),
        )
    }

    test("auto-commits high-confidence typo when word is invalid and margin is clear") {
        val tracker = AutoCommitRevertTracker()
        val top = WordSuggestionCandidate(text = "the", confidence = 0.92, isEligibleForAutoCommit = true)
        val second = WordSuggestionCandidate(text = "tea", confidence = 0.65, isEligibleForAutoCommit = false)

        val chosen = tracker.selectAutoCommitCandidate(
            typedWord = "teh",
            candidates = listOf(top, second),
            isTypedWordValidInDict = false,
            autoCommitEnabled = true,
        )
        chosen shouldBe top
    }

    test("never auto-commits when typed word is already a valid DE or EN word") {
        val tracker = AutoCommitRevertTracker()
        val top = WordSuggestionCandidate(text = "Gift", confidence = 0.95, isEligibleForAutoCommit = true)

        tracker.selectAutoCommitCandidate(
            typedWord = "gift",
            candidates = listOf(top),
            isTypedWordValidInDict = true,
            autoCommitEnabled = true,
        ).shouldBeNull()
    }

    test("never auto-commits when confidence margin over runner-up is too small") {
        val tracker = AutoCommitRevertTracker()
        val top = WordSuggestionCandidate(text = "schon", confidence = 0.82, isEligibleForAutoCommit = true)
        val second = WordSuggestionCandidate(text = "schön", confidence = 0.78, isEligibleForAutoCommit = true)

        tracker.selectAutoCommitCandidate(
            typedWord = "schpn",
            candidates = listOf(top, second),
            isTypedWordValidInDict = false,
            autoCommitEnabled = true,
        ).shouldBeNull()
    }

    test("1-step immediate backspace reverts committed text and suppresses re-auto-commit for that word") {
        val tracker = AutoCommitRevertTracker()
        val cand = WordSuggestionCandidate(text = "the", confidence = 0.92, isEligibleForAutoCommit = true)

        tracker.recordAutoCommit(
            originalWord = "teh",
            committedWord = "the",
            trailingSeparator = " ",
            endCursorOffset = 10,
            candidate = cand,
        )

        val revert = tracker.consumeRevert(contentOf("hello the ", cursor = 10))
        revert.shouldNotBeNull()
        revert.charsToDelete shouldBe 4
        revert.restoreText shouldBe "teh"
        revert.revertedCandidate shouldBe cand

        // Immediate second backspace does not re-trigger revert
        tracker.consumeRevert(contentOf("hello teh", cursor = 9)).shouldBeNull()

        // Word is now suppressed for this session
        tracker.isSuppressed("teh").shouldBeTrue()
        tracker.selectAutoCommitCandidate(
            typedWord = "teh",
            candidates = listOf(cand),
            isTypedWordValidInDict = false,
            autoCommitEnabled = true,
        ).shouldBeNull()
    }

    test("cursor movement or non-backspace edit clears pending revert while keeping suppression") {
        val tracker = AutoCommitRevertTracker()
        val cand = WordSuggestionCandidate(text = "für", confidence = 0.90, isEligibleForAutoCommit = true)

        tracker.recordAutoCommit(
            originalWord = "fuer",
            committedWord = "für",
            trailingSeparator = " ",
            endCursorOffset = 4,
            candidate = cand,
        )
        tracker.clearPendingRevert()
        tracker.consumeRevert(contentOf("für ", cursor = 4)).shouldBeNull()
        tracker.isSuppressed("fuer").shouldBeFalse()
    }

    test("resetSession clears pending revert and suppressed words") {
        val tracker = AutoCommitRevertTracker()
        val cand = WordSuggestionCandidate(text = "the", confidence = 0.92, isEligibleForAutoCommit = true)
        tracker.recordAutoCommit("teh", "the", " ", 4, cand)
        tracker.consumeRevert(contentOf("the ", cursor = 4)).shouldNotBeNull()
        tracker.isSuppressed("teh").shouldBeTrue()

        tracker.resetSession()
        tracker.isSuppressed("teh").shouldBeFalse()
    }

    test("MOST_LIKELY_WORD mode auto-accepts top predicted completion when typed word is invalid") {
        val tracker = AutoCommitRevertTracker()
        val prefixTop = WordSuggestionCandidate(text = "wahrscheinlich", confidence = 0.58, isEligibleForAutoCommit = false)
        val second = WordSuggestionCandidate(text = "wahr", confidence = 0.45, isEligibleForAutoCommit = false)

        // Not auto-committed in HIGH_CONFIDENCE_FIXES mode
        tracker.selectAutoCommitCandidate(
            typedWord = "wahrsc",
            candidates = listOf(prefixTop, second),
            isTypedWordValidInDict = false,
            autoCommitEnabled = true,
            mode = AutoCommitMode.HIGH_CONFIDENCE_FIXES,
        ).shouldBeNull()

        // Auto-committed in MOST_LIKELY_WORD mode
        tracker.selectAutoCommitCandidate(
            typedWord = "wahrsc",
            candidates = listOf(prefixTop, second),
            isTypedWordValidInDict = false,
            autoCommitEnabled = true,
            mode = AutoCommitMode.MOST_LIKELY_WORD,
        ) shouldBe prefixTop

        // Still never touches an already valid DE/EN word
        tracker.selectAutoCommitCandidate(
            typedWord = "gift",
            candidates = listOf(prefixTop),
            isTypedWordValidInDict = true,
            autoCommitEnabled = true,
            mode = AutoCommitMode.MOST_LIKELY_WORD,
        ).shouldBeNull()
    }

    test("annotateHighlight marks only the exact candidate that Space will commit") {
        val tracker = AutoCommitRevertTracker()
        val c1 = WordSuggestionCandidate(text = "wahrscheinlich", confidence = 0.62, isEligibleForAutoCommit = false)
        val c2 = WordSuggestionCandidate(text = "Wahrheit", confidence = 0.50, isEligibleForAutoCommit = true)

        // OFF mode highlights nothing
        val off = tracker.annotateHighlight("wahrsc", listOf(c1, c2), isTypedWordValidInDict = false, mode = AutoCommitMode.OFF)
        off.none { it.isEligibleForAutoCommit }.shouldBeTrue()

        // MOST_LIKELY_WORD highlights only c1 (top candidate) and inserts verbatim "keep" chip at index 1
        val mostLikely = tracker.annotateHighlight("wahrsc", listOf(c1, c2), isTypedWordValidInDict = false, mode = AutoCommitMode.MOST_LIKELY_WORD)
        mostLikely[0].text.toString() shouldBe "wahrscheinlich"
        mostLikely[0].isEligibleForAutoCommit.shouldBeTrue()
        mostLikely[1].text.toString() shouldBe "wahrsc"
        mostLikely[1].secondaryText.toString() shouldBe AutoCommitRevertTracker.VERBATIM_KEEP_LABEL
        mostLikely[1].isEligibleForAutoCommit.shouldBeFalse()
        mostLikely[2].text.toString() shouldBe "Wahrheit"
        mostLikely[2].isEligibleForAutoCommit.shouldBeFalse()

        // Suppressing via verbatim chip removes auto-commit highlight
        tracker.suppressWord("wahrsc")
        val afterSuppress = tracker.annotateHighlight("wahrsc", listOf(c1, c2), isTypedWordValidInDict = false, mode = AutoCommitMode.MOST_LIKELY_WORD)
        afterSuppress.none { it.isEligibleForAutoCommit }.shouldBeTrue()

        // Valid word highlights nothing for standard non-override candidates
        val valid = tracker.annotateHighlight("gift", listOf(c1, c2), isTypedWordValidInDict = true, mode = AutoCommitMode.MOST_LIKELY_WORD)
        valid.none { it.isEligibleForAutoCommit }.shouldBeTrue()
    }

    test("contextual real-word override auto-commits on Space, shows verbatim keep chip without duplicate, and reverts on Backspace") {
        val tracker = AutoCommitRevertTracker()
        val overrideCand = MyboardWordSuggestionCandidate(
            text = "them",
            confidence = 0.88,
            isEligibleForAutoCommit = true,
            isContextualRealWordOverride = true,
        )
        val otherCand = MyboardWordSuggestionCandidate(
            text = "the",
            confidence = 0.58,
            isEligibleForAutoCommit = false,
        )
        val typedCand = MyboardWordSuggestionCandidate(
            text = "then",
            confidence = 0.25,
            isEligibleForAutoCommit = false,
        )
        val candidates = listOf(overrideCand, otherCand, typedCand)

        // OFF mode never auto-commits even a verified contextual real-word override
        tracker.selectAutoCommitCandidate(
            typedWord = "then",
            candidates = candidates,
            isTypedWordValidInDict = true,
            autoCommitEnabled = false,
            mode = AutoCommitMode.OFF,
        ).shouldBeNull()

        // HIGH_CONFIDENCE_FIXES auto-commits the verified override
        tracker.selectAutoCommitCandidate(
            typedWord = "then",
            candidates = candidates,
            isTypedWordValidInDict = true,
            autoCommitEnabled = true,
            mode = AutoCommitMode.HIGH_CONFIDENCE_FIXES,
        ) shouldBe overrideCand

        // annotateHighlight highlights "them", places "then (keep)" at index 1 without duplicating "then"
        val highlighted = tracker.annotateHighlight(
            typedWord = "then",
            candidates = candidates,
            isTypedWordValidInDict = true,
            mode = AutoCommitMode.HIGH_CONFIDENCE_FIXES,
        )
        highlighted.map { it.text.toString() } shouldBe listOf("them", "then", "the")
        highlighted[0].isEligibleForAutoCommit.shouldBeTrue()
        highlighted[1].secondaryText.toString() shouldBe AutoCommitRevertTracker.VERBATIM_KEEP_LABEL
        highlighted[1].isEligibleForAutoCommit.shouldBeFalse()
        highlighted[2].isEligibleForAutoCommit.shouldBeFalse()

        // Space auto-commit followed by immediate Backspace restores "then" and suppresses re-override
        tracker.recordAutoCommit(
            originalWord = "then",
            committedWord = "them",
            trailingSeparator = " ",
            endCursorOffset = "now I want them ".length,
            candidate = overrideCand,
        )
        val revert = tracker.consumeRevert(contentOf("now I want them "))
        revert.shouldNotBeNull()
        revert.charsToDelete shouldBe 5
        revert.restoreText shouldBe "then"

        tracker.selectAutoCommitCandidate(
            typedWord = "then",
            candidates = candidates,
            isTypedWordValidInDict = true,
            autoCommitEnabled = true,
            mode = AutoCommitMode.HIGH_CONFIDENCE_FIXES,
        ).shouldBeNull()
    }

    test("isAutoCommitTrigger matches Space, sentence/clause punctuation, closing quotes/brackets, and newline") {
        val triggers = listOf(" ", "\n", ".", ",", "?", "!", ";", ":", "…", "‽", ")", "]", "}", "\"", "”", "\u201C", "»", "«")
        for (sep in triggers) {
            AutoCommitRevertTracker.isAutoCommitTrigger(sep, KeyVariation.NORMAL).shouldBeTrue()
            AutoCommitRevertTracker.isAutoCommitTrigger(sep, KeyVariation.ALL).shouldBeTrue()
        }

        val nonTriggers = listOf("", "a", "Z", "5", "'", "\u2019", "-", "@", "/", "\\", "_", "(", "[", "{", "#", "$", "€", "  ", "...", "hello")
        for (text in nonTriggers) {
            AutoCommitRevertTracker.isAutoCommitTrigger(text, KeyVariation.NORMAL).shouldBeFalse()
        }

        // URI fields allow Space (search queries) but block punctuation like '.' (domains)
        AutoCommitRevertTracker.isAutoCommitTrigger(" ", KeyVariation.URI).shouldBeTrue()
        AutoCommitRevertTracker.isAutoCommitTrigger(".", KeyVariation.URI).shouldBeFalse()
        AutoCommitRevertTracker.isAutoCommitTrigger("?", KeyVariation.URI).shouldBeFalse()
        AutoCommitRevertTracker.isAutoCommitTrigger("\n", KeyVariation.URI).shouldBeFalse()

        // Email and password fields never trigger auto-commit
        for (variation in listOf(KeyVariation.EMAIL_ADDRESS, KeyVariation.PASSWORD)) {
            AutoCommitRevertTracker.isAutoCommitTrigger(" ", variation).shouldBeFalse()
            AutoCommitRevertTracker.isAutoCommitTrigger(".", variation).shouldBeFalse()
            AutoCommitRevertTracker.isAutoCommitTrigger(",", variation).shouldBeFalse()
        }

        // Enter editor actions (Send/Done) trigger only in normal text fields
        AutoCommitRevertTracker.isAutoCommitTriggerOnEnterAction(KeyVariation.NORMAL).shouldBeTrue()
        AutoCommitRevertTracker.isAutoCommitTriggerOnEnterAction(KeyVariation.URI).shouldBeFalse()
        AutoCommitRevertTracker.isAutoCommitTriggerOnEnterAction(KeyVariation.EMAIL_ADDRESS).shouldBeFalse()
        AutoCommitRevertTracker.isAutoCommitTriggerOnEnterAction(KeyVariation.PASSWORD).shouldBeFalse()
    }

    test("punctuation and newline auto-commits revert cleanly in 1 Backspace step and suppress re-auto-commit") {
        val separators = listOf(".", "?", "!", ",", "\n", "")
        for (sep in separators) {
            val tracker = AutoCommitRevertTracker()
            val cand = WordSuggestionCandidate(text = "Warum", confidence = 0.93, isEligibleForAutoCommit = true)
            val prefix = "Hallo "
            val afterCommit = "${prefix}Warum$sep"

            tracker.recordAutoCommit(
                originalWord = "Warun",
                committedWord = "Warum",
                trailingSeparator = sep,
                endCursorOffset = afterCommit.length,
                candidate = cand,
            )

            val revert = tracker.consumeRevert(contentOf(afterCommit))
            revert.shouldNotBeNull()
            revert.charsToDelete shouldBe ("Warum$sep").length
            revert.restoreText shouldBe "Warun"
            revert.revertedCandidate shouldBe cand
            tracker.isSuppressed("Warun").shouldBeTrue()

            // Re-typing punctuation after revert does not auto-commit again in this session
            tracker.selectAutoCommitCandidate(
                typedWord = "Warun",
                candidates = listOf(cand),
                isTypedWordValidInDict = false,
                autoCommitEnabled = true,
            ).shouldBeNull()
        }
    }

    test("skips auto-commit and highlight for words attached to domain/email/path/identifier/emoji prefixes") {
        val tracker = AutoCommitRevertTracker()
        val top = WordSuggestionCandidate(text = "the", confidence = 0.95, isEligibleForAutoCommit = true)

        val blockedPrefixes = listOf("myboard.", "user@", "https://", "C:\\", "snake_", ":", "v2")
        for (prefix in blockedPrefixes) {
            tracker.selectAutoCommitCandidate(
                typedWord = "teh",
                candidates = listOf(top),
                isTypedWordValidInDict = false,
                autoCommitEnabled = true,
                precedingContext = prefix,
            ).shouldBeNull()

            val highlighted = tracker.annotateHighlight(
                typedWord = "teh",
                candidates = listOf(top),
                isTypedWordValidInDict = false,
                mode = AutoCommitMode.HIGH_CONFIDENCE_FIXES,
                precedingContext = prefix,
            )
            highlighted.none { it.isEligibleForAutoCommit }.shouldBeTrue()
        }

        // Allowed prose prefixes (start of text, space, comma, open paren/quote, hyphen)
        val allowedPrefixes = listOf("", "Hallo ", "Hallo,", "(", "\"", "Auto-")
        for (prefix in allowedPrefixes) {
            tracker.selectAutoCommitCandidate(
                typedWord = "teh",
                candidates = listOf(top),
                isTypedWordValidInDict = false,
                autoCommitEnabled = true,
                precedingContext = prefix,
            ) shouldBe top
        }
    }

    test("never auto-commits non-word candidates such as EmojiSuggestionCandidate even in MOST_LIKELY_WORD mode") {
        val tracker = AutoCommitRevertTracker()
        val emojiCand = EmojiSuggestionCandidate(
            emoji = Emoji(value = "😀", name = "smile", keywords = emptyList()),
            showName = false,
            confidence = 0.95,
        )

        tracker.selectAutoCommitCandidate(
            typedWord = "smiel",
            candidates = listOf(emojiCand),
            isTypedWordValidInDict = false,
            autoCommitEnabled = true,
            mode = AutoCommitMode.MOST_LIKELY_WORD,
        ).shouldBeNull()
    }

    test("SmartbarSwitchPolicy keeps collapsed Smartbar collapsed and only switches when unfolded") {
        // Collapsed stays collapsed regardless of suggestions or selection
        SmartbarSwitchPolicy.shouldShowSharedActions(userUnfolded = false, hasSuggestions = false, hasSelection = false).shouldBeFalse()
        SmartbarSwitchPolicy.shouldShowSharedActions(userUnfolded = false, hasSuggestions = true, hasSelection = false).shouldBeFalse()
        SmartbarSwitchPolicy.shouldShowSharedActions(userUnfolded = false, hasSuggestions = false, hasSelection = true).shouldBeFalse()

        // Unfolded shows icons when no suggestions are shown, switches to suggestions when present
        SmartbarSwitchPolicy.shouldShowSharedActions(userUnfolded = true, hasSuggestions = false, hasSelection = false).shouldBeTrue()
        SmartbarSwitchPolicy.shouldShowSharedActions(userUnfolded = true, hasSuggestions = true, hasSelection = false).shouldBeFalse()
        SmartbarSwitchPolicy.shouldShowSharedActions(userUnfolded = true, hasSuggestions = true, hasSelection = true).shouldBeTrue()
    }
})
