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

import de.teamknowledge.myboard.llm.MlServiceStatus
import de.teamknowledge.myboard.llm.ModelMetadata
import de.teamknowledge.myboard.llm.MyboardLlmBackend
import de.teamknowledge.myboard.llm.NextWordPrediction
import dev.patrickgold.florisboard.ime.core.Subtype
import dev.patrickgold.florisboard.ime.nlp.WordSuggestionCandidate
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.k3lp.lib.text.asK3String
import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3SurroundingText
import org.k3lp.runtime.K3TextRange

private class NoOpLlmBackend : MyboardLlmBackend {
    override val statusFlow: StateFlow<MlServiceStatus> = MutableStateFlow(MlServiceStatus.IDLE_UNLOADED)
    override val modelInfoFlow: StateFlow<ModelMetadata> = MutableStateFlow(ModelMetadata.Unloaded)
    override fun isReady(): Boolean = false
    override fun triggerLazyWarmup(modelPath: String, nCtx: Int, nThreads: Int) {}
    override suspend fun ensureModelLoaded(modelPath: String, nCtx: Int, nThreads: Int, useMmap: Boolean): Boolean = false
    override suspend fun predictNextWords(contextUtf8: String, maxWords: Int, maxSubwordsPerWord: Int): List<NextWordPrediction> = emptyList()
    override suspend fun predictPrefixWords(contextBeforeWordUtf8: String, prefixUtf8: String, maxWords: Int, maxSubwordsPerWord: Int): List<NextWordPrediction> = emptyList()
    override suspend fun scoreCandidates(contextBeforeWordUtf8: String, candidates: List<String>): FloatArray? = null
    override fun clearKvCache() {}
    override fun notifyIdle(unloadDelayMs: Long) {}
    override fun cancelIdleUnload() {}
    override fun unloadModel() {}
}

class PersonalLexiconTest : FunSpec({
    fun baseDict(): BilingualDictionaryEngine = BilingualDictionaryEngine.fromTsvLines(
        deLines = listOf("Haus\t150", "Heute\t160", "morgen\t155", "danke\t166", "Danke\t175", "Dank\t160"),
        enLines = listOf("the\t220", "house\t152", "keyboard\t140"),
    )

    test("explicit keep immediately promotes unknown words and ignores already-known base words") {
        val dict = baseDict()
        val overlay = PersonalLexiconOverlay()
        dict.personalOverlay = overlay

        dict.isValidWord("Myboard").shouldBeFalse()
        overlay.recordExplicitKeep("Myboard", alreadyInBaseDict = false, sessionId = 1)
        dict.isValidWord("Myboard").shouldBeTrue()
        dict.isProtectedValidWord("Myboard", LanguageBias.DE).shouldBeTrue()

        // Typo and prefix of confirmed personal word now work
        dict.suggest("Mybaord", languageBias = LanguageBias.DE).first().word shouldBe "Myboard"
        dict.suggest("Mybo", languageBias = LanguageBias.DE).map { it.word } shouldContain "Myboard"

        // Already-known base words are not added as personal learned entries
        overlay.recordExplicitKeep("Haus", alreadyInBaseDict = true, sessionId = 1)
        overlay.snapshotConfirmedWords().map { it.word } shouldNotContain "Haus"
    }

    test("two-strike implicit promotion requires separate sessions so one-off typos are never learned") {
        val dict = baseDict()
        val overlay = PersonalLexiconOverlay()
        dict.personalOverlay = overlay

        // First use in session 1 -> stays staged/unconfirmed
        overlay.recordWordCommitted("Omarchy", alreadyInBaseDict = false, sessionId = 1)
        dict.isValidWord("Omarchy").shouldBeFalse()

        // Repeated in the SAME session -> still unconfirmed
        overlay.recordWordCommitted("Omarchy", alreadyInBaseDict = false, sessionId = 1)
        dict.isValidWord("Omarchy").shouldBeFalse()

        // Deliberate reuse in session 2 -> promoted to confirmed!
        overlay.recordWordCommitted("Omarchy", alreadyInBaseDict = false, sessionId = 2)
        dict.isValidWord("Omarchy").shouldBeTrue()
        overlay.snapshotConfirmedWords().map { it.word } shouldContain "Omarchy"
    }

    test("word shape filter rejects URLs, emails, digits, ALL-CAPS codes, and single letters") {
        PersonalLexiconOverlay.isValidWordShape("Myboard").shouldBeTrue()
        PersonalLexiconOverlay.isValidWordShape("Bücherwurm").shouldBeTrue()
        PersonalLexiconOverlay.isValidWordShape("don't").shouldBeTrue()
        PersonalLexiconOverlay.isValidWordShape("a").shouldBeFalse()
        PersonalLexiconOverlay.isValidWordShape("IBAN").shouldBeFalse()
        PersonalLexiconOverlay.isValidWordShape("user@example.com").shouldBeFalse()
        PersonalLexiconOverlay.isValidWordShape("abc123").shouldBeFalse()
        PersonalLexiconOverlay.isValidWordShape("foo/bar").shouldBeFalse()
    }

    test("blocking a base dictionary word suppresses it from validity and suggestions") {
        val dict = baseDict()
        val overlay = PersonalLexiconOverlay()
        dict.personalOverlay = overlay

        dict.isValidWord("Dank").shouldBeTrue()
        overlay.blockWord("Dank")
        dict.isValidWord("Dank").shouldBeFalse()
        dict.suggest("Dankr", languageBias = LanguageBias.DE).map { it.word } shouldNotContain "Dank"

        overlay.unblockWord("Dank").shouldBeTrue()
        dict.isValidWord("Dank").shouldBeTrue()
    }

    test("TSV export and import round-trips both learned and blocked entries") {
        val overlay1 = PersonalLexiconOverlay()
        overlay1.addManualWord("Myboard")
        overlay1.addManualWord("Teamknowledge")
        overlay1.blockWord("Dank")
        val tsv = overlay1.exportTsv()

        val overlay2 = PersonalLexiconOverlay()
        val imported = overlay2.importTsv(tsv)
        imported shouldBe 3
        overlay2.isConfirmedPersonalWord("Myboard").shouldBeTrue()
        overlay2.isConfirmedPersonalWord("Teamknowledge").shouldBeTrue()
        overlay2.isBlocked("Dank").shouldBeTrue()
    }

    test("provider respects personalLearningEnabled toggle and hard privacy gate") {
        runTest {
            val dict = baseDict()
            val overlay = PersonalLexiconOverlay()
            var learningEnabled = false
            val provider = MyboardTransformerSuggestionProvider(
                llmBackend = NoOpLlmBackend(),
                configProvider = {
                    MyboardAiRuntimeConfig(
                        enabled = true,
                        personalLearningEnabled = learningEnabled,
                    )
                },
                dictionaryLoader = { dict },
                personalOverlay = overlay,
            )
            // Ensure dictionary loads and binds overlay
            provider.suggest(
                subtype = Subtype.DEFAULT,
                content = K3Content(
                    selection = K3TextRange(4),
                    composition = null,
                    surroundingText = K3SurroundingText("Haus", "", ""),
                    inputContext = "Haus".asK3String(),
                ),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )

            val keepCand = WordSuggestionCandidate(
                text = "Geheimwort",
                secondaryText = AutoCommitRevertTracker.VERBATIM_KEEP_LABEL,
            )
            // Toggle OFF -> nothing learned
            provider.recordCandidateAccepted(keepCand, isPrivate = false)
            overlay.isConfirmedPersonalWord("Geheimwort").shouldBeFalse()

            // Toggle ON but PRIVATE session -> nothing learned
            learningEnabled = true
            provider.recordCandidateAccepted(keepCand, isPrivate = true)
            overlay.isConfirmedPersonalWord("Geheimwort").shouldBeFalse()

            // Toggle ON and non-private -> learned immediately
            provider.recordCandidateAccepted(keepCand, isPrivate = false)
            overlay.isConfirmedPersonalWord("Geheimwort").shouldBeTrue()

            // Long-press removeSuggestion deletes personal word and blocks base word
            provider.removeSuggestion(Subtype.DEFAULT, WordSuggestionCandidate("Geheimwort")).shouldBeTrue()
            overlay.isConfirmedPersonalWord("Geheimwort").shouldBeFalse()

            provider.removeSuggestion(Subtype.DEFAULT, WordSuggestionCandidate("Dank")).shouldBeTrue()
            overlay.isBlocked("Dank").shouldBeTrue()
        }
    }
})
