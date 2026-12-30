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
import dev.patrickgold.florisboard.ime.editor.InputAttributes
import dev.patrickgold.florisboard.ime.nlp.SuggestionCandidate
import dev.patrickgold.florisboard.ime.nlp.WordSuggestionCandidate
import dev.patrickgold.florisboard.ime.text.key.KeyVariation
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.k3lp.lib.text.asK3String
import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3SurroundingText
import org.k3lp.runtime.K3TextRange
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class FakeLlmBackend(
    var ready: Boolean = true,
    var loadSucceeds: Boolean = ready,
    var loadDelayMs: Long = 0L,
    var simulateUnloadOnFirstPredict: Boolean = false,
    var nextWordsResult: List<NextWordPrediction> = emptyList(),
    var prefixWordsResult: List<NextWordPrediction> = emptyList(),
    var scoreResult: FloatArray? = null,
    var scoreProvider: ((List<String>) -> FloatArray?)? = null,
    var scoreDelayMs: Long = 0L,
) : MyboardLlmBackend {
    private val _statusFlow = MutableStateFlow(if (ready) MlServiceStatus.READY else MlServiceStatus.IDLE_UNLOADED)
    override val statusFlow: StateFlow<MlServiceStatus> = _statusFlow
    override val modelInfoFlow: StateFlow<ModelMetadata> = MutableStateFlow(ModelMetadata.Unloaded)

    var clearKvCount = 0
    var idleNotifiedMs: Long? = null
    var scoreCalls = 0
    var nextWordCalls = 0
    var prefixWordCalls = 0
    var ensureLoadCalls = 0
    var warmupCalls = 0
    var lastNextWordContext: String? = null

    override fun isReady(): Boolean = ready

    override fun triggerLazyWarmup(modelPath: String, nCtx: Int, nThreads: Int) {
        warmupCalls++
    }

    override suspend fun ensureModelLoaded(modelPath: String, nCtx: Int, nThreads: Int, useMmap: Boolean): Boolean {
        ensureLoadCalls++
        if (loadDelayMs > 0) delay(loadDelayMs)
        if (loadSucceeds) {
            ready = true
            _statusFlow.value = MlServiceStatus.READY
            return true
        }
        return false
    }

    override suspend fun predictNextWords(
        contextUtf8: String,
        maxWords: Int,
        maxSubwordsPerWord: Int,
    ): List<NextWordPrediction> {
        nextWordCalls++
        lastNextWordContext = contextUtf8
        if (simulateUnloadOnFirstPredict && nextWordCalls == 1) {
            ready = false
            _statusFlow.value = MlServiceStatus.IDLE_UNLOADED
            return emptyList()
        }
        if (scoreDelayMs > 0) delay(scoreDelayMs)
        return nextWordsResult.take(maxWords)
    }

    override suspend fun predictPrefixWords(
        contextBeforeWordUtf8: String,
        prefixUtf8: String,
        maxWords: Int,
        maxSubwordsPerWord: Int,
    ): List<NextWordPrediction> {
        prefixWordCalls++
        if (scoreDelayMs > 0) delay(scoreDelayMs)
        return prefixWordsResult.take(maxWords)
    }

    override suspend fun scoreCandidates(contextBeforeWordUtf8: String, candidates: List<String>): FloatArray? {
        scoreCalls++
        if (scoreDelayMs > 0) delay(scoreDelayMs)
        return scoreProvider?.invoke(candidates) ?: scoreResult
    }

    override fun clearKvCache() {
        clearKvCount++
    }

    override fun notifyIdle(unloadDelayMs: Long) {
        idleNotifiedMs = unloadDelayMs
    }

    override fun cancelIdleUnload() {}

    override fun unloadModel() {}
}

@OptIn(ExperimentalCoroutinesApi::class)
class MyboardTransformerSuggestionProviderTest : FunSpec({
    val testDict = BilingualDictionaryEngine.fromTsvLines(
        deLines = listOf(
            "schon\t180",
            "schön\t170",
            "Haus\t140",
            "hat\t190",
            "heute\t175",
            "morgen\t160",
            "essen\t106",
            "Essen\t110",
        ),
        enLines = listOf(
            "the\t222",
            "there\t180",
            "their\t175",
            "house\t152",
        ),
    )

    fun contentOf(textBefore: String, textAfter: String = ""): K3Content {
        return K3Content(
            selection = K3TextRange(textBefore.length),
            composition = null,
            surroundingText = K3SurroundingText(textBefore = textBefore, textAfter = textAfter),
            inputContext = textBefore.asK3String(),
        )
    }

    test("privacy gate blocks password, visible password, web password, incognito, and no-personalized-learning") {
        MyboardPrivacyGate.isPrivateOrSensitive(
            isIncognitoMode = false,
            keyVariation = KeyVariation.NORMAL,
            inputVariation = InputAttributes.Variation.NORMAL,
        ).shouldBeFalse()

        MyboardPrivacyGate.isPrivateOrSensitive(
            isIncognitoMode = true,
            keyVariation = KeyVariation.NORMAL,
            inputVariation = InputAttributes.Variation.NORMAL,
        ).shouldBeTrue()

        MyboardPrivacyGate.isPrivateOrSensitive(
            isIncognitoMode = false,
            keyVariation = KeyVariation.PASSWORD,
            inputVariation = InputAttributes.Variation.NORMAL,
        ).shouldBeTrue()

        MyboardPrivacyGate.isPrivateOrSensitive(
            isIncognitoMode = false,
            keyVariation = KeyVariation.NORMAL,
            inputVariation = InputAttributes.Variation.WEB_PASSWORD,
        ).shouldBeTrue()

        MyboardPrivacyGate.isPrivateOrSensitive(
            isIncognitoMode = false,
            keyVariation = KeyVariation.NORMAL,
            inputVariation = InputAttributes.Variation.NORMAL,
            flagNoPersonalizedLearning = true,
        ).shouldBeTrue()
    }

    test("private session immediately returns empty list and clears KV cache in :ml") {
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val backend = FakeLlmBackend(ready = true)
            val provider = MyboardTransformerSuggestionProvider(
                llmBackend = backend,
                configProvider = { MyboardAiRuntimeConfig(enabled = true, activeModelPath = "/fake/model.gguf") },
                dictionaryLoader = { testDict },
                ioDispatcher = dispatcher,
            )

            val result = provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("secret"),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = true,
            )
            result.shouldBeEmpty()
            backend.clearKvCount shouldBe 1
            backend.scoreCalls shouldBe 0
        }
    }

    test("mid-word dictionary plus LM score fusion reranks candidates using context and respects E Ink diff") {
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val backend = FakeLlmBackend(
                ready = true,
                // Strongly prefer candidate index 1 ("schön") over index 0 ("schon")
                scoreResult = floatArrayOf(-8.0f, -0.4f),
            )
            val refinedEmissions = mutableListOf<List<SuggestionCandidate>>()
            val provider = MyboardTransformerSuggestionProvider(
                llmBackend = backend,
                configProvider = {
                    MyboardAiRuntimeConfig(
                        enabled = true,
                        activeModelPath = "/fake/model.gguf",
                        debounceMs = 100L,
                    )
                },
                dictionaryLoader = { testDict },
                onRefinedCandidates = { _, list -> refinedEmissions.add(list) },
                ioDispatcher = dispatcher,
            )

            val immediate = provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("Das Wetter ist sehr schon"),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            immediate.shouldNotBeEmpty()
            immediate.first().text.toString() shouldBe "schon"

            // Before debounce fires, :ml has not been called
            advanceTimeBy(50L)
            runCurrent()
            backend.scoreCalls shouldBe 0

            // After debounce fires, :ml reranks and emits refined candidates because top-3 order changed
            advanceTimeBy(60L)
            runCurrent()
            backend.scoreCalls shouldBe 1
            refinedEmissions.size shouldBe 1
            val top = refinedEmissions.first().first()
            top.text.toString() shouldBe "schön"
            // "schon" is implausible (-8.0) while umlaut neighbor "schön" (-0.4, editCost=0.18) fits overwhelmingly
            // after 4 preceding words -> promoted to contextual real-word override.
            top.isEligibleForAutoCommit.shouldBeTrue()
            (top as MyboardWordSuggestionCandidate).isContextualRealWordOverride.shouldBeTrue()
        }
    }

    test("contextual real-word override corrects 'now I want then' to 'them' even when 'the' has higher raw LM prob") {
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val enDict = BilingualDictionaryEngine.fromTsvLines(
                deLines = emptyList(),
                enLines = listOf(
                    "now\t205",
                    "I\t230",
                    "want\t195",
                    "then\t215",
                    "them\t210",
                    "the\t250",
                    "they\t220",
                    "than\t200",
                ),
            )
            val backend = FakeLlmBackend(
                ready = true,
                scoreProvider = { candidates ->
                    FloatArray(candidates.size) { i ->
                        when (candidates[i]) {
                            "the" -> -6.01f   // deletion (editCost=0.65): excluded from real-word override
                            "them" -> -8.01f  // adjacent key n<->m (editCost=0.45): real Gemma-3-270M-IT score, netGain=+2.82
                            "they" -> -11.98f // distant key (editCost=1.0)
                            "then" -> -11.95f // implausible after "now I want "
                            "than" -> -12.56f
                            else -> -14.0f
                        }
                    }
                },
            )
            val refined = mutableListOf<List<SuggestionCandidate>>()
            val provider = MyboardTransformerSuggestionProvider(
                llmBackend = backend,
                configProvider = {
                    MyboardAiRuntimeConfig(
                        enabled = true,
                        activeModelPath = "/fake/model.gguf",
                        debounceMs = 80L,
                    )
                },
                dictionaryLoader = { enDict },
                onRefinedCandidates = { _, list -> refined.add(list) },
                ioDispatcher = dispatcher,
            )

            // Immediate dictionary stage must never auto-commit a valid word
            val immediate = provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("now I want then"),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            immediate.first().text.toString() shouldBe "then"
            immediate.none { it.isEligibleForAutoCommit }.shouldBeTrue()

            // After transformer scoring, "them" wins the contextual real-word override
            advanceTimeBy(90L)
            runCurrent()
            refined.size shouldBe 1
            val top = refined.first().first()
            top.text.toString() shouldBe "them"
            top.isEligibleForAutoCommit.shouldBeTrue()
            (top as MyboardWordSuggestionCandidate).isContextualRealWordOverride.shouldBeTrue()
        }
    }

    test("contextual real-word override works for German 'Ich bin mit sicher' -> 'mir' despite prefix-heavy dictionary") {
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val deDict = BilingualDictionaryEngine.fromTsvLines(
                deLines = listOf(
                    "Ich\t230",
                    "bin\t210",
                    "mit\t235",
                    "mir\t215",
                    "Mitte\t180",
                    "Mittel\t178",
                    "Mittag\t175",
                    "Mitarbeiter\t174",
                    "Mitglied\t172",
                    "mitteilen\t170",
                    "mitnehmen\t168",
                    "mitbringen\t166",
                    "mitmachen\t164",
                    "mittlerweile\t162",
                ),
                enLines = emptyList(),
            )
            val backend = FakeLlmBackend(
                ready = true,
                scoreProvider = { candidates ->
                    FloatArray(candidates.size) { i ->
                        when (candidates[i]) {
                            "mir" -> -3.5f
                            "mit" -> -9.8f
                            else -> -11.5f
                        }
                    }
                },
            )
            val refined = mutableListOf<List<SuggestionCandidate>>()
            val provider = MyboardTransformerSuggestionProvider(
                llmBackend = backend,
                configProvider = {
                    MyboardAiRuntimeConfig(
                        enabled = true,
                        activeModelPath = "/fake/model.gguf",
                        debounceMs = 80L,
                    )
                },
                dictionaryLoader = { deDict },
                onRefinedCandidates = { _, list -> refined.add(list) },
                ioDispatcher = dispatcher,
            )

            provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("Ich bin mit"),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            advanceTimeBy(90L)
            runCurrent()
            refined.size shouldBe 1
            val top = refined.first().first()
            top.text.toString() shouldBe "mir"
            top.isEligibleForAutoCommit.shouldBeTrue()
            (top as MyboardWordSuggestionCandidate).isContextualRealWordOverride.shouldBeTrue()
        }
    }

    test("contextual real-word override works for adjacent transposition 'Please send the from' -> 'form'") {
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val enDict = BilingualDictionaryEngine.fromTsvLines(
                deLines = emptyList(),
                enLines = listOf("Please\t190", "send\t180", "the\t250", "from\t225", "form\t195"),
            )
            val backend = FakeLlmBackend(
                ready = true,
                scoreProvider = { candidates ->
                    FloatArray(candidates.size) { i ->
                        when (candidates[i]) {
                            "form" -> -3.8f
                            "from" -> -10.2f
                            else -> -12.0f
                        }
                    }
                },
            )
            val refined = mutableListOf<List<SuggestionCandidate>>()
            val provider = MyboardTransformerSuggestionProvider(
                llmBackend = backend,
                configProvider = {
                    MyboardAiRuntimeConfig(
                        enabled = true,
                        activeModelPath = "/fake/model.gguf",
                        debounceMs = 80L,
                    )
                },
                dictionaryLoader = { enDict },
                onRefinedCandidates = { _, list -> refined.add(list) },
                ioDispatcher = dispatcher,
            )

            provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("Please send the from"),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            advanceTimeBy(90L)
            runCurrent()
            refined.size shouldBe 1
            val top = refined.first().first()
            top.text.toString() shouldBe "form"
            top.isEligibleForAutoCommit.shouldBeTrue()
            (top as MyboardWordSuggestionCandidate).isContextualRealWordOverride.shouldBeTrue()
        }
    }

    test("contextual real-word override guardrails block plausible valid words, sentence starts, deletions, distant edits, and ties") {
        val typedExact = BilingualDictionaryEngine.DictCandidate(
            word = "then", score = 1.15, confidence = 0.98, editCost = 0.0,
            isExact = true, isPrefix = false, isAutoCommitCandidate = false, deFreq = 0, enFreq = 215,
        )
        val closeAdj = BilingualDictionaryEngine.DictCandidate(
            word = "them", score = 0.88, confidence = 0.60, editCost = 0.45,
            isExact = false, isPrefix = false, isAutoCommitCandidate = false, deFreq = 0, enFreq = 210,
        )
        val deletion = BilingualDictionaryEngine.DictCandidate(
            word = "the", score = 0.85, confidence = 0.58, editCost = 0.65,
            isExact = false, isPrefix = false, isAutoCommitCandidate = false, deFreq = 0, enFreq = 250,
        )
        val distant = BilingualDictionaryEngine.DictCandidate(
            word = "they", score = 0.72, confidence = 0.50, editCost = 1.0,
            isExact = false, isPrefix = false, isAutoCommitCandidate = false, deFreq = 0, enFreq = 220,
        )

        // 1. Typed word is itself plausible (-4.5 > -6.0): must NOT override even with strong neighbor
        val plausibleTyped = CandidateScoreFusion.fuseMidWordCandidates(
            typedWord = "then",
            dictCandidates = listOf(typedExact, closeAdj),
            lmLogProbs = floatArrayOf(-4.5f, -0.5f),
            isTypedWordValidInDict = true,
            sourceProvider = null,
            maxCandidates = 5,
            precedingContext = "now I want ",
        )
        plausibleTyped.none { it.isEligibleForAutoCommit }.shouldBeTrue()

        // 2. Sentence start after period (0 words in current sentence): must NOT override
        val sentenceStart = CandidateScoreFusion.fuseMidWordCandidates(
            typedWord = "then",
            dictCandidates = listOf(typedExact, closeAdj),
            lmLogProbs = floatArrayOf(-10.5f, -3.5f),
            isTypedWordValidInDict = true,
            sourceProvider = null,
            maxCandidates = 5,
            precedingContext = "I went home. ",
        )
        sentenceStart.none { it.isEligibleForAutoCommit }.shouldBeTrue()

        // 3. Only deletion ("the", editCost=0.65) is probable while close neighbor is not: must NOT override
        val deletionOnly = CandidateScoreFusion.fuseMidWordCandidates(
            typedWord = "then",
            dictCandidates = listOf(typedExact, deletion, closeAdj),
            lmLogProbs = floatArrayOf(-10.5f, -2.5f, -10.0f),
            isTypedWordValidInDict = true,
            sourceProvider = null,
            maxCandidates = 5,
            precedingContext = "now I want ",
        )
        deletionOnly.none { it.isEligibleForAutoCommit }.shouldBeTrue()

        // 4. Only distant edit ("they", editCost=1.0) is probable: must NOT override
        val distantOnly = CandidateScoreFusion.fuseMidWordCandidates(
            typedWord = "then",
            dictCandidates = listOf(typedExact, distant),
            lmLogProbs = floatArrayOf(-11.0f, -2.5f),
            isTypedWordValidInDict = true,
            sourceProvider = null,
            maxCandidates = 5,
            precedingContext = "now I want ",
        )
        distantOnly.none { it.isEligibleForAutoCommit }.shouldBeTrue()

        // 5. Two close-edit candidates nearly tied (< 1.2 nats margin): must NOT guess blindly
        val closeTie = BilingualDictionaryEngine.DictCandidate(
            word = "ther", score = 0.85, confidence = 0.58, editCost = 0.45,
            isExact = false, isPrefix = false, isAutoCommitCandidate = false, deFreq = 0, enFreq = 180,
        )
        val ambiguous = CandidateScoreFusion.fuseMidWordCandidates(
            typedWord = "then",
            dictCandidates = listOf(typedExact, closeAdj, closeTie),
            lmLogProbs = floatArrayOf(-11.0f, -3.5f, -4.0f),
            isTypedWordValidInDict = true,
            sourceProvider = null,
            maxCandidates = 5,
            precedingContext = "now I want ",
        )
        ambiguous.none { it.isEligibleForAutoCommit }.shouldBeTrue()

        // 6. Short 2-letter valid word ("on" -> "in"): must NOT override
        val onExact = BilingualDictionaryEngine.DictCandidate(
            word = "on", score = 1.15, confidence = 0.98, editCost = 0.0,
            isExact = true, isPrefix = false, isAutoCommitCandidate = false, deFreq = 0, enFreq = 220,
        )
        val inAdj = BilingualDictionaryEngine.DictCandidate(
            word = "in", score = 0.88, confidence = 0.60, editCost = 0.45,
            isExact = false, isPrefix = false, isAutoCommitCandidate = false, deFreq = 0, enFreq = 230,
        )
        val shortWord = CandidateScoreFusion.fuseMidWordCandidates(
            typedWord = "on",
            dictCandidates = listOf(onExact, inAdj),
            lmLogProbs = floatArrayOf(-11.0f, -2.0f),
            isTypedWordValidInDict = true,
            sourceProvider = null,
            maxCandidates = 5,
            precedingContext = "see you ",
        )
        shortWord.none { it.isEligibleForAutoCommit }.shouldBeTrue()

        // 7. Single-word context protects plausible valid 2-word starts like "I gave" vs "I have"
        val gaveExact = BilingualDictionaryEngine.DictCandidate(
            word = "gave", score = 1.12, confidence = 0.96, editCost = 0.0,
            isExact = true, isPrefix = false, isAutoCommitCandidate = false, deFreq = 0, enFreq = 165,
        )
        val haveAdj = BilingualDictionaryEngine.DictCandidate(
            word = "have", score = 0.88, confidence = 0.60, editCost = 0.45,
            isExact = false, isPrefix = false, isAutoCommitCandidate = false, deFreq = 0, enFreq = 215,
        )
        val singleWordPlausible = CandidateScoreFusion.fuseMidWordCandidates(
            typedWord = "gave",
            dictCandidates = listOf(gaveExact, haveAdj),
            lmLogProbs = floatArrayOf(-6.2f, -2.0f),
            isTypedWordValidInDict = true,
            sourceProvider = null,
            maxCandidates = 5,
            precedingContext = "I ",
        )
        singleWordPlausible.none { it.isEligibleForAutoCommit }.shouldBeTrue()
    }

    test("contextual real-word override corrects 'Would live', 'I'd live', and 'I would live' to 'love' while protecting 'I live'") {
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val enDict = BilingualDictionaryEngine.fromTsvLines(
                deLines = listOf("live\t118", "love\t94", "life\t94"),
                enLines = listOf(
                    "would\t171",
                    "I\t230",
                    "I'd\t180",
                    "live\t151",
                    "love\t160",
                    "life\t162",
                    "lived\t146",
                    "lives\t140",
                ),
            )
            var currentScenario = "would"
            val backend = FakeLlmBackend(
                ready = true,
                scoreProvider = { candidates ->
                    FloatArray(candidates.size) { i ->
                        when (currentScenario) {
                            "would" -> when (candidates[i]) {
                                "love" -> -6.0f   // elliptical "Would love to!"
                                "life" -> -10.5f
                                "live" -> -11.5f  // broken sentence-start "Would live"
                                else -> -13.0f
                            }
                            "id" -> when (candidates[i]) {
                                "love" -> -2.2f
                                "life" -> -12.5f
                                "live" -> -8.2f
                                else -> -13.0f
                            }
                            "i_would" -> when (candidates[i]) {
                                "love" -> -2.6f   // ~37x more probable than "live" after "I would "
                                "life" -> -13.0f
                                "live" -> -6.2f
                                else -> -12.0f
                            }
                            else -> when (candidates[i]) {
                                "love" -> -4.2f
                                "live" -> -6.2f   // valid "I live" (only ~7x gap, and > -7.0 single-word ceiling)
                                else -> -12.0f
                            }
                        }
                    }
                },
            )
            val refined = mutableListOf<List<SuggestionCandidate>>()
            val provider = MyboardTransformerSuggestionProvider(
                llmBackend = backend,
                configProvider = {
                    MyboardAiRuntimeConfig(
                        enabled = true,
                        activeModelPath = "/fake/model.gguf",
                        debounceMs = 80L,
                    )
                },
                dictionaryLoader = { enDict },
                onRefinedCandidates = { _, list -> refined.add(list) },
                ioDispatcher = dispatcher,
            )

            // 1. Single-word sentence start: "Would live" -> "love"
            currentScenario = "would"
            provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("Would live"),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            advanceTimeBy(90L)
            runCurrent()
            refined.size shouldBe 1
            refined.last().first().text.toString() shouldBe "love"
            refined.last().first().isEligibleForAutoCommit.shouldBeTrue()
            (refined.last().first() as MyboardWordSuggestionCandidate).isContextualRealWordOverride.shouldBeTrue()

            // 2. Contraction single-word context: "I'd live" -> "love"
            currentScenario = "id"
            provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("I'd live"),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            advanceTimeBy(90L)
            runCurrent()
            refined.last().first().text.toString() shouldBe "love"
            refined.last().first().isEligibleForAutoCommit.shouldBeTrue()

            // 3. Multi-word context: "I would live" -> "love"
            currentScenario = "i_would"
            provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("I would live"),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            advanceTimeBy(90L)
            runCurrent()
            refined.last().first().text.toString() shouldBe "love"
            refined.last().first().isEligibleForAutoCommit.shouldBeTrue()

            // 4. Valid single-word context: "I live" must NOT auto-commit to "love"
            currentScenario = "i_live"
            refined.clear()
            val immediateILive = provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("I live"),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            immediateILive.none { it.isEligibleForAutoCommit }.shouldBeTrue()
            advanceTimeBy(90L)
            runCurrent()
            refined.all { list -> list.none { it.isEligibleForAutoCommit } }.shouldBeTrue()
        }
    }

    test("mid-word LLM prefix prediction injects and ranks 'having' over 'had'/'has' for 'I have been thinking about ha'") {
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val enDict = BilingualDictionaryEngine.fromTsvLines(
                deLines = listOf("hat\t195"),
                enLines = listOf("had\t210", "has\t208", "have\t205", "happy\t170"),
            )
            val backend = FakeLlmBackend(
                ready = true,
                // LLM injects "having" even though it wasn't in the top dict candidates for "ha"
                prefixWordsResult = listOf(NextWordPrediction("having", 0.35f)),
                scoreProvider = { candidates ->
                    FloatArray(candidates.size) { i ->
                        when (candidates[i]) {
                            "having" -> -2.5f
                            "have" -> -7.5f
                            "had" -> -11.0f
                            "has" -> -11.5f
                            else -> -12.0f
                        }
                    }
                },
            )
            val refined = mutableListOf<List<SuggestionCandidate>>()
            val provider = MyboardTransformerSuggestionProvider(
                llmBackend = backend,
                configProvider = {
                    MyboardAiRuntimeConfig(
                        enabled = true,
                        activeModelPath = "/fake/model.gguf",
                        debounceMs = 100L,
                    )
                },
                dictionaryLoader = { enDict },
                onRefinedCandidates = { _, list -> refined.add(list) },
                ioDispatcher = dispatcher,
            )

            provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("I have been thinking about ha"),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )

            advanceTimeBy(110L)
            runCurrent()
            backend.prefixWordCalls shouldBe 1
            backend.scoreCalls shouldBe 1
            refined.size shouldBe 1
            refined.first().first().text.toString() shouldBe "having"
        }
    }

    test("E Ink diff suppression skips duplicate emission when visible top-3 are unchanged") {
        val a = listOf(
            WordSuggestionCandidate("Haus", confidence = 0.9, isEligibleForAutoCommit = true),
            WordSuggestionCandidate("hat", confidence = 0.6, isEligibleForAutoCommit = false),
            WordSuggestionCandidate("heute", confidence = 0.5, isEligibleForAutoCommit = false),
            WordSuggestionCandidate("extraA", confidence = 0.2, isEligibleForAutoCommit = false),
        )
        val b = listOf(
            WordSuggestionCandidate("Haus", confidence = 0.95, isEligibleForAutoCommit = true),
            WordSuggestionCandidate("hat", confidence = 0.62, isEligibleForAutoCommit = false),
            WordSuggestionCandidate("heute", confidence = 0.51, isEligibleForAutoCommit = false),
            WordSuggestionCandidate("extraB", confidence = 0.3, isEligibleForAutoCommit = false),
        )
        val c = listOf(
            WordSuggestionCandidate("Haus", confidence = 0.95, isEligibleForAutoCommit = false),
            WordSuggestionCandidate("hat", confidence = 0.62, isEligibleForAutoCommit = false),
            WordSuggestionCandidate("heute", confidence = 0.51, isEligibleForAutoCommit = false),
        )

        CandidateScoreFusion.hasVisibleTop3Changed(a, b).shouldBeFalse()
        CandidateScoreFusion.hasVisibleTop3Changed(a, c).shouldBeTrue()
    }

    test("post-space next-word prediction emits after debounce and is never eligible for auto-commit") {
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val backend = FakeLlmBackend(
                ready = true,
                nextWordsResult = listOf(
                    NextWordPrediction("morgen", 0.45f),
                    NextWordPrediction("heute", 0.25f),
                    NextWordPrediction("Abend", 0.15f),
                ),
            )
            val refined = mutableListOf<List<SuggestionCandidate>>()
            val provider = MyboardTransformerSuggestionProvider(
                llmBackend = backend,
                configProvider = {
                    MyboardAiRuntimeConfig(
                        enabled = true,
                        activeModelPath = "/fake/model.gguf",
                        debounceMs = 100L,
                    )
                },
                dictionaryLoader = { testDict },
                onRefinedCandidates = { _, list -> refined.add(list) },
                ioDispatcher = dispatcher,
            )

            val immediate = provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("Ich komme "),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            immediate.shouldBeEmpty()

            advanceTimeBy(110L)
            runCurrent()
            backend.nextWordCalls shouldBe 1
            refined.size shouldBe 1
            refined.first().map { it.text.toString() } shouldBe listOf("morgen", "heute", "Abend")
            refined.first().none { it.isEligibleForAutoCommit }.shouldBeTrue()
        }
    }

    test("post-space next-word prediction reloads unloaded model and immediately emits predictions without another keystroke") {
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val backend = FakeLlmBackend(
                ready = false,
                loadSucceeds = true,
                loadDelayMs = 150L,
                nextWordsResult = listOf(
                    NextWordPrediction("morgen", 0.45f),
                    NextWordPrediction("heute", 0.25f),
                ),
            )
            val refined = mutableListOf<List<SuggestionCandidate>>()
            val provider = MyboardTransformerSuggestionProvider(
                llmBackend = backend,
                configProvider = {
                    MyboardAiRuntimeConfig(
                        enabled = true,
                        activeModelPath = "/fake/model.gguf",
                        debounceMs = 80L,
                    )
                },
                dictionaryLoader = { testDict },
                onRefinedCandidates = { _, list -> refined.add(list) },
                ioDispatcher = dispatcher,
            )

            provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("Ich komme "),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            backend.warmupCalls shouldBe 1

            advanceTimeBy(85L)
            runCurrent()
            backend.ensureLoadCalls shouldBe 1
            refined.shouldBeEmpty()

            // Once reload completes, predictions are emitted for the same cursor position immediately
            advanceTimeBy(160L)
            runCurrent()
            backend.nextWordCalls shouldBe 1
            refined.size shouldBe 1
            refined.first().map { it.text.toString() } shouldBe listOf("morgen", "heute")
        }
    }

    test("post-space prediction recovers automatically if :ml unloads concurrently between load check and inference") {
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val backend = FakeLlmBackend(
                ready = true,
                loadSucceeds = true,
                simulateUnloadOnFirstPredict = true,
                nextWordsResult = listOf(
                    NextWordPrediction("morgen", 0.50f),
                    NextWordPrediction("heute", 0.30f),
                ),
            )
            val refined = mutableListOf<List<SuggestionCandidate>>()
            val provider = MyboardTransformerSuggestionProvider(
                llmBackend = backend,
                configProvider = {
                    MyboardAiRuntimeConfig(
                        enabled = true,
                        activeModelPath = "/fake/model.gguf",
                        debounceMs = 80L,
                    )
                },
                dictionaryLoader = { testDict },
                onRefinedCandidates = { _, list -> refined.add(list) },
                ioDispatcher = dispatcher,
            )

            provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("Ich komme\u00A0"),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            advanceTimeBy(90L)
            runCurrent()

            // First predict detected concurrent unload, reloaded once, and retried with normalized ASCII space
            backend.ensureLoadCalls shouldBe 2
            backend.nextWordCalls shouldBe 2
            backend.lastNextWordContext shouldBe "Ich komme "
            refined.size shouldBe 1
            refined.first().map { it.text.toString() } shouldBe listOf("morgen", "heute")
        }
    }

    test("empty field triggers eager lazy warmup when model is not yet ready") {
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val backend = FakeLlmBackend(ready = false, loadSucceeds = true)
            val provider = MyboardTransformerSuggestionProvider(
                llmBackend = backend,
                configProvider = {
                    MyboardAiRuntimeConfig(
                        enabled = true,
                        activeModelPath = "/fake/model.gguf",
                    )
                },
                dictionaryLoader = { testDict },
                ioDispatcher = dispatcher,
            )

            val immediate = provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf(""),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            immediate.shouldBeEmpty()
            backend.warmupCalls shouldBe 1
        }
    }

    test("stale post-space epoch does not emit predictions if user keeps typing while model reloads") {
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val backend = FakeLlmBackend(
                ready = false,
                loadSucceeds = true,
                loadDelayMs = 200L,
                nextWordsResult = listOf(NextWordPrediction("morgen", 0.50f)),
            )
            val refined = mutableListOf<List<SuggestionCandidate>>()
            val provider = MyboardTransformerSuggestionProvider(
                llmBackend = backend,
                configProvider = {
                    MyboardAiRuntimeConfig(
                        enabled = true,
                        activeModelPath = "/fake/model.gguf",
                        debounceMs = 80L,
                    )
                },
                dictionaryLoader = { testDict },
                onRefinedCandidates = { _, list -> refined.add(list) },
                ioDispatcher = dispatcher,
            )

            provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("Ich komme "),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            advanceTimeBy(100L)
            runCurrent()
            backend.ensureLoadCalls shouldBe 1

            // User starts typing next word before reload finishes
            provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("Ich komme h"),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            advanceTimeBy(300L)
            runCurrent()

            // Post-space prediction was cancelled by the newer mid-word epoch
            backend.nextWordCalls shouldBe 0
        }
    }

    test("IPC null timeout fallback keeps dictionary candidates intact without emitting errors") {
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val backend = FakeLlmBackend(ready = true, scoreResult = null)
            val refined = mutableListOf<List<SuggestionCandidate>>()
            val provider = MyboardTransformerSuggestionProvider(
                llmBackend = backend,
                configProvider = {
                    MyboardAiRuntimeConfig(
                        enabled = true,
                        activeModelPath = "/fake/model.gguf",
                        debounceMs = 90L,
                    )
                },
                dictionaryLoader = { testDict },
                onRefinedCandidates = { _, list -> refined.add(list) },
                ioDispatcher = dispatcher,
            )

            val immediate = provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("Das Wetter ist schon"),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            immediate.first().text.toString() shouldBe "schon"

            advanceTimeBy(100L)
            runCurrent()
            backend.scoreCalls shouldBe 1
            refined.shouldBeEmpty()
        }
    }

    test("onFinishInputView arms idle unload timer in :ml") {
        val backend = FakeLlmBackend(ready = true)
        val provider = MyboardTransformerSuggestionProvider(
            llmBackend = backend,
            configProvider = { MyboardAiRuntimeConfig(idleUnloadSeconds = 60) },
            dictionaryLoader = { testDict },
        )
        provider.onFinishInputView()
        backend.idleNotifiedMs shouldBe 60_000L
    }

    test("MyboardTextContext parses active word and plans mid-word and post-space completions cleanly") {
        val midWord = contentOf("Ich gehe nach haus")
        val parsedMid = MyboardTextContext.parse(midWord).shouldNotBeNull()
        parsedMid.currentWord shouldBe "haus"
        parsedMid.precedingContext shouldBe "Ich gehe nach "
        parsedMid.isPostSpace.shouldBeFalse()

        val planMid = MyboardTextContext.planCompletion(midWord, "Haus").shouldNotBeNull()
        planMid.charsToDeleteBeforeCursor shouldBe 4
        planMid.textToInsert shouldBe "Haus "
        planMid.newSurroundingText.textBefore shouldBe "Ich gehe nach Haus "

        val postSpace = contentOf("Ich gehe ")
        val planNext = MyboardTextContext.planCompletion(postSpace, "morgen").shouldNotBeNull()
        planNext.charsToDeleteBeforeCursor shouldBe 0
        planNext.textToInsert shouldBe "morgen "
        planNext.newSurroundingText.textBefore shouldBe "Ich gehe morgen "

        // Avoid duplicate space if textAfter already starts with space
        val beforeSpace = contentOf("teh", textAfter = " world")
        val planBeforeSpace = MyboardTextContext.planCompletion(beforeSpace, "the").shouldNotBeNull()
        planBeforeSpace.textToInsert shouldBe "the"
    }

    test("MyboardModelRepository validates GGUF magic header and sanitizes filenames") {
        val validHeader = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .put('G'.code.toByte()).put('G'.code.toByte()).put('U'.code.toByte()).put('F'.code.toByte())
            .putInt(3)
            .array()
        val validRes = MyboardModelRepository.validateGgufHeader(ByteArrayInputStream(validHeader))
        validRes shouldBe MyboardModelRepository.HeaderValidation.Valid(3)

        val badHeader = "NOT_GGUF".toByteArray()
        (MyboardModelRepository.validateGgufHeader(ByteArrayInputStream(badHeader)) is MyboardModelRepository.HeaderValidation.Invalid).shouldBeTrue()

        val shortHeader = "GGU".toByteArray()
        (MyboardModelRepository.validateGgufHeader(ByteArrayInputStream(shortHeader)) is MyboardModelRepository.HeaderValidation.Invalid).shouldBeTrue()

        MyboardModelRepository.sanitizeFileName("../gemma 3 270m.gguf") shouldBe "gemma_3_270m.gguf"
        MyboardModelRepository.sanitizeFileName("my_model") shouldBe "my_model.gguf"
    }

    test("Stage 2 fuzzy LLM logit rescue recovers OOV typo words as non-prefix auto-commit candidates") {
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val backend = FakeLlmBackend(
                ready = true,
                // Simulate Stage 2 fuzzy logit rescue returning "gestrahlt" for OOV "geszrahlt"
                prefixWordsResult = listOf(NextWordPrediction("gestrahlt", 0.72f)),
                scoreResult = floatArrayOf(-1.2f),
            )
            val refinedEmissions = mutableListOf<List<SuggestionCandidate>>()
            val provider = MyboardTransformerSuggestionProvider(
                llmBackend = backend,
                configProvider = {
                    MyboardAiRuntimeConfig(
                        enabled = true,
                        activeModelPath = "/fake/model.gguf",
                        debounceMs = 80L,
                    )
                },
                dictionaryLoader = { testDict }, // "gestrahlt" is NOT in testDict
                onRefinedCandidates = { _, list -> refinedEmissions.add(list) },
                ioDispatcher = dispatcher,
            )

            val immediate = provider.suggest(
                subtype = Subtype.DEFAULT,
                content = contentOf("Sie hat über das ganze Gesicht geszrahlt"),
                maxCandidateCount = 5,
                allowPossiblyOffensive = false,
                isPrivateSession = false,
            )
            immediate.shouldBeEmpty()

            advanceTimeBy(100L)
            runCurrent()
            refinedEmissions.size shouldBe 1
            val rescued = refinedEmissions.first().first()
            rescued.text.toString() shouldBe "gestrahlt"
            rescued.isEligibleForAutoCommit.shouldBeTrue()
        }
    }
})
