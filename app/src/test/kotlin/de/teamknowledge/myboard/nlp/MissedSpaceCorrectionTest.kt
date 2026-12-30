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

import dev.patrickgold.florisboard.ime.core.Subtype
import dev.patrickgold.florisboard.ime.text.key.KeyVariation
import dev.patrickgold.florisboard.lib.FlorisLocale
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.k3lp.lib.text.asK3String
import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3SurroundingText
import org.k3lp.runtime.K3TextRange
import java.io.File

class MissedSpaceCorrectionTest : FunSpec({
    val dictionary by lazy {
        File("src/main/assets", MyboardTransformerSuggestionProvider.ASSET_BINARY_TRIE)
            .inputStream().use { BilingualDictionaryEngine.fromBinaryStream(it) }
    }
    val subtype = Subtype.DEFAULT.copy(
        primaryLocale = FlorisLocale.from("de", "DE"),
        secondaryLocales = listOf(Subtype.DEFAULT.primaryLocale),
    )
    val config = MyboardAiRuntimeConfig(
        enabled = true,
        activeModelPath = null,
        autoCommitEnabled = true,
        autoAcceptMostLikelyWord = false,
    )

    fun offlineProvider(
        backend: FakeLlmBackend = FakeLlmBackend(ready = false),
        runtimeConfig: MyboardAiRuntimeConfig = config,
    ) =
        MyboardTransformerSuggestionProvider(
            llmBackend = backend,
            configProvider = { runtimeConfig },
            dictionaryLoader = { dictionary },
        )

    suspend fun MyboardTransformerSuggestionProvider.suggestFor(content: K3Content, isPrivate: Boolean = false) = suggest(
        subtype = subtype,
        content = content,
        maxCandidateCount = 8,
        allowPossiblyOffensive = false,
        isPrivateSession = isPrivate,
    )

    test("thebbuilding offers the building in the visible suggestions without an LLM") {
        val backend = FakeLlmBackend(ready = false)
        val provider = offlineProvider(backend)

        val candidates = provider.suggestFor(missedSpaceContent("We walked past thebbuilding"))

        backend.warmupCalls shouldBe 0
        backend.ensureLoadCalls shouldBe 0
        backend.prefixWordCalls shouldBe 0
        backend.scoreCalls shouldBe 0
        candidates.take(3).map { it.text.toString() } shouldContain "the building"
    }

    test("high-confidence Space commits the building and immediate Backspace restores thebbuilding") {
        val provider = offlineProvider()
        val tracker = AutoCommitRevertTracker()
        val original = missedSpaceContent("We walked past thebbuilding")
        val parsed = MyboardTextContext.parse(original).shouldNotBeNull()
        val candidates = provider.suggestFor(original)
        val isValid = provider.isProtectedValidWord(parsed.currentWord, parsed.precedingContext)
        val highlighted = tracker.annotateHighlight(
            typedWord = parsed.currentWord,
            candidates = candidates,
            isTypedWordValidInDict = isValid,
            mode = config.autoCommitMode,
            precedingContext = parsed.precedingContext,
        )
        highlighted.take(3).filter { it.isEligibleForAutoCommit }.map { it.text.toString() } shouldBe
            listOf("the building")

        fun spaceCandidate() = tracker.selectAutoCommitCandidate(
            typedWord = parsed.currentWord,
            candidates = highlighted,
            isTypedWordValidInDict = isValid,
            autoCommitEnabled = config.autoCommitEnabled,
            mode = config.autoCommitMode,
            precedingContext = parsed.precedingContext,
        )

        val separator = " "
        AutoCommitRevertTracker.isAutoCommitTrigger(separator, KeyVariation.NORMAL) shouldBe true
        val chosen = spaceCandidate().shouldNotBeNull()
        val replacement = chosen.text.toString()
        replacement shouldBe "the building"
        val commit = MyboardTextContext.planReplaceBeforeCursor(
            content = original,
            charsToDelete = parsed.currentWord.length,
            textToInsert = replacement + separator,
        ).shouldNotBeNull()
        commit.newSurroundingText.textBefore shouldBe "We walked past the building "
        tracker.recordAutoCommit(
            originalWord = parsed.currentWord,
            committedWord = replacement,
            trailingSeparator = separator,
            endCursorOffset = commit.newSelection.min,
            candidate = chosen,
        )

        val committed = missedSpaceContent(commit.newSurroundingText.textBefore)
        val revert = tracker.consumeRevert(committed).shouldNotBeNull()
        val undo = MyboardTextContext.planReplaceBeforeCursor(committed, revert.charsToDelete, revert.restoreText)
            .shouldNotBeNull()
        undo.newSurroundingText shouldBe original.surroundingText
        undo.newSelection shouldBe original.selection
        tracker.consumeRevert(missedSpaceContent(undo.newSurroundingText.textBefore)) shouldBe null
        spaceCandidate() shouldBe null
    }

    test("turning off auto-accept keeps the missed-space suggestion available for tapping") {
        val manualConfig = config.copy(autoCommitEnabled = false)
        val provider = offlineProvider(runtimeConfig = manualConfig)
        val content = missedSpaceContent("We walked past thebbuilding")
        val candidates = provider.suggestFor(content)
        val parsed = MyboardTextContext.parse(content).shouldNotBeNull()
        val visible = AutoCommitRevertTracker().annotateHighlight(
            typedWord = parsed.currentWord,
            candidates = candidates,
            isTypedWordValidInDict = provider.isProtectedValidWord(parsed.currentWord, parsed.precedingContext),
            mode = manualConfig.autoCommitMode,
            precedingContext = parsed.precedingContext,
        )

        visible.take(3).map { it.text.toString() } shouldContain "the building"
        visible.none { it.isEligibleForAutoCommit } shouldBe true
    }

    test("word prediction settings and private sessions suppress missed-space suggestions") {
        val content = missedSpaceContent("We walked past thebbuilding")

        offlineProvider(runtimeConfig = config.copy(enabled = false)).suggestFor(content).isEmpty() shouldBe true
        offlineProvider().suggestFor(content, isPrivate = true).isEmpty() shouldBe true
    }

    for ((input, expected) in listOf(
        "We walked past thebuilding" to "the building",
        "Thebuilding" to "The building",
        "We walked past THEBBUILDING" to "THE BUILDING",
        "We met atnhome" to "at home",
        "Ich habe keinevAhnung" to "keine Ahnung",
    )) {
        test("$input offers $expected in the visible suggestions") {
            val candidates = offlineProvider().suggestFor(missedSpaceContent(input))

            candidates.take(3).map { it.text.toString() } shouldContain expected
        }
    }

    for ((prefix, word) in listOf(
        "We went " to "nowhere",
        "Please bring the " to "notebook",
        "Wir brauchen eine " to "Taschenlampe",
    )) {
        test("dictionary-valid $word stays intact even though both parts are words") {
            val provider = offlineProvider()
            val candidates = provider.suggestFor(missedSpaceContent(prefix + word))
            val isProtected = provider.isProtectedValidWord(word, prefix)

            isProtected shouldBe true
            candidates.none { ' ' in it.text } shouldBe true
            AutoCommitRevertTracker().selectAutoCommitCandidate(
                typedWord = word,
                candidates = candidates,
                isTypedWordValidInDict = isProtected,
                autoCommitEnabled = config.autoCommitEnabled,
                mode = config.autoCommitMode,
                precedingContext = prefix,
            ) shouldBe null
        }
    }

    test("productive German compound stays intact even when absent from the bundled dictionary") {
        val provider = offlineProvider()
        val candidates = provider.suggestFor(missedSpaceContent("Wir reparieren das Hauslicht"))

        provider.isValidWord("Hauslicht") shouldBe false
        provider.isValidWord("Haus") shouldBe true
        provider.isValidWord("Licht") shouldBe true
        candidates.none { ' ' in it.text } shouldBe true
    }

    test("a stray key inside a dictionary word keeps the joined spelling available") {
        val candidates = offlineProvider().suggestFor(missedSpaceContent("We found somevthing"))

        candidates.map { it.text.toString() } shouldContain "something"
        candidates.none { ' ' in it.text } shouldBe true
    }

    test("a stray top-row key does not trigger high-confidence Space splitting") {
        val provider = offlineProvider()
        val prefix = "We walked past "
        val word = "thepbuilding"
        val candidates = provider.suggestFor(missedSpaceContent(prefix + word))
        val chosen = AutoCommitRevertTracker().selectAutoCommitCandidate(
            typedWord = word,
            candidates = candidates,
            isTypedWordValidInDict = provider.isProtectedValidWord(word, prefix),
            autoCommitEnabled = config.autoCommitEnabled,
            mode = config.autoCommitMode,
            precedingContext = prefix,
        )

        (chosen != null && ' ' in chosen.text) shouldBe false
    }
})

private fun missedSpaceContent(textBefore: String) = K3Content(
    selection = K3TextRange(textBefore.length),
    composition = null,
    surroundingText = K3SurroundingText(textBefore = textBefore),
    inputContext = textBefore.asK3String(),
)
