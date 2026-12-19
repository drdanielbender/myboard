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

import android.content.Context
import androidx.compose.ui.graphics.vector.ImageVector
import de.teamknowledge.myboard.llm.MyboardLlmBackend
import de.teamknowledge.myboard.llm.MyboardLlmEngine
import dev.patrickgold.florisboard.ime.core.Subtype
import dev.patrickgold.florisboard.ime.nlp.SuggestionCandidate
import dev.patrickgold.florisboard.ime.nlp.SuggestionProvider
import dev.patrickgold.florisboard.ime.nlp.WordSuggestionCandidate
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.k3lp.runtime.K3Content
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.exp
import kotlin.math.min

/**
 * Runtime snapshot of Myboard AI preferences (decoupled from JetPref for JVM unit tests).
 */
data class MyboardAiRuntimeConfig(
    val enabled: Boolean = true,
    val activeModelPath: String? = null,
    val autoCommitEnabled: Boolean = true,
    val autoAcceptMostLikelyWord: Boolean = false,
    val personalLearningEnabled: Boolean = false,
    val nThreads: Int = MyboardLlmEngine.DEFAULT_THREADS,
    val nCtx: Int = MyboardLlmEngine.DEFAULT_CTX,
    val idleUnloadSeconds: Int = 60,
    val debounceMs: Long = 105L,
) {
    val autoCommitMode: AutoCommitMode
        get() = when {
            !autoCommitEnabled -> AutoCommitMode.OFF
            autoAcceptMostLikelyWord -> AutoCommitMode.MOST_LIKELY_WORD
            else -> AutoCommitMode.HIGH_CONFIDENCE_FIXES
        }
}

/**
 * Myboard word suggestion candidate carrying whether this candidate passed the strict
 * transformer noisy-channel real-word contextual override gate (allowing Space auto-commit
 * over a dictionary-valid word that does not fit the preceding sentence context).
 */
data class MyboardWordSuggestionCandidate(
    override val text: CharSequence,
    override val secondaryText: CharSequence? = null,
    override val confidence: Double = 0.0,
    override val isEligibleForAutoCommit: Boolean = false,
    override val isEligibleForUserRemoval: Boolean = true,
    override val sourceProvider: SuggestionProvider? = null,
    val isContextualRealWordOverride: Boolean = false,
) : SuggestionCandidate {
    override val icon: ImageVector? = null
}

/**
 * Pure score-fusion, contextual real-word error (RWE) override, & E Ink candidate diff helpers
 * (unit-tested on JVM).
 */
object CandidateScoreFusion {
    /** Maximum key-proximity edit cost eligible for a real-word contextual override. */
    const val REAL_WORD_MAX_EDIT_COST = 0.55

    /** Minimum word length eligible for a real-word contextual override. */
    const val REAL_WORD_MIN_LENGTH = 3

    /** Minimum preceding words in the current sentence required for a real-word override. */
    const val REAL_WORD_MIN_CONTEXT_WORDS = 1

    /**
     * Typed word must itself have low contextual LM log-probability (i.e. genuinely does not
     * fit the preceding context) before a real-word override is considered (2+ context words).
     */
    const val REAL_WORD_TYPED_MAX_LOG_PROB = -5.8

    /**
     * Stricter typed-word implausibility ceiling when only 1 preceding word is available in the
     * current sentence (e.g. allows `"Would live"` -> `"Would love"`, while protecting valid
     * 2-word starts like `"I gave"` vs `"I have"` or `"I live"` vs `"I love"`).
     */
    const val REAL_WORD_SINGLE_WORD_TYPED_MAX_LOG_PROB = -7.0

    /**
     * Replacement candidate must itself be contextually plausible. Uses -12.0 to accommodate
     * large-vocabulary instruction-tuned models (e.g. 262k-vocab Gemma-3-270M-IT) at high-entropy
     * verb-object positions where a single function word ("to") absorbs most probability mass.
     */
    const val REAL_WORD_CANDIDATE_MIN_LOG_PROB = -12.0

    /** Typing-channel penalty weight λ in `S(w) = logP_LM(w | C) - λ * editCost(typed, w)`. */
    const val REAL_WORD_EDIT_LAMBDA = 2.5

    /**
     * Minimum net noisy-channel gain `S(w*) - logP_LM(typed | C)` in nats required to override
     * a valid dictionary word with 2+ preceding words (e.g. for an adjacent-key slip at
     * editCost=0.45, requires `ΔlogP >= 2.2 + 2.5*0.45 = 3.325` nats ≈ 28× more probable in context).
     */
    const val REAL_WORD_MIN_NET_GAIN = 2.2

    /**
     * Stricter minimum net noisy-channel gain in nats when only 1 preceding word is available
     * (for editCost=0.45, requires `ΔlogP >= 2.4 + 2.5*0.45 = 3.525` nats ≈ 34× more probable).
     */
    const val REAL_WORD_SINGLE_WORD_MIN_NET_GAIN = 2.4

    /** Minimum noisy-channel score lead over the runner-up eligible real-word replacement. */
    const val REAL_WORD_RUNNER_UP_MARGIN = 1.2

    private const val UNSCORED_LOG_PROB_FLOOR = -90.0

    /**
     * Fuses dictionary candidates with contextual LM log-probabilities from `:ml`.
     *
     * Preserves bilingual safety invariants:
     * - Without transformer LM scores (dictionary-only), valid typed words are never auto-committed.
     * - Prefix completions are never promoted to `isEligibleForAutoCommit`.
     * - When [isTypedWordValidInDict] is true AND [lmLogProbs] is present, a close physical-typo
     *   neighbor may be promoted as a [MyboardWordSuggestionCandidate.isContextualRealWordOverride]
     *   only when the Bayesian noisy-channel log-likelihood ratio proves the typed word does not
     *   fit [precedingContext] while the neighbor fits overwhelmingly better.
     */
    fun fuseMidWordCandidates(
        typedWord: String,
        dictCandidates: List<BilingualDictionaryEngine.DictCandidate>,
        lmLogProbs: FloatArray?,
        isTypedWordValidInDict: Boolean,
        sourceProvider: SuggestionProvider?,
        maxCandidates: Int,
        precedingContext: String = "",
    ): List<SuggestionCandidate> {
        if (dictCandidates.isEmpty()) return emptyList()
        if (lmLogProbs == null || lmLogProbs.isEmpty()) {
            return dictCandidates.take(maxCandidates).map { dc ->
                MyboardWordSuggestionCandidate(
                    text = dc.word,
                    confidence = dc.confidence,
                    isEligibleForAutoCommit = dc.isAutoCommitCandidate && !isTypedWordValidInDict,
                    sourceProvider = sourceProvider,
                    isContextualRealWordOverride = false,
                )
            }
        }

        val scoredCount = min(dictCandidates.size, lmLogProbs.size)
        val lmProbs = normalizedSoftmax(lmLogProbs, scoredCount, temperature = 1.5)
        val realWordOverride = if (isTypedWordValidInDict) {
            findContextualRealWordOverride(
                typedWord = typedWord,
                precedingContext = precedingContext,
                dictCandidates = dictCandidates,
                lmLogProbs = lmLogProbs,
                scoredCount = scoredCount,
            )
        } else {
            null
        }

        val fused = dictCandidates.mapIndexed { idx, dc ->
            val hasLmSignal = idx < scoredCount && lmLogProbs[idx].toDouble() > UNSCORED_LOG_PROB_FLOOR
            val lmProb = if (hasLmSignal) lmProbs[idx] else 0.0
            val isRealWordWinner = realWordOverride != null && realWordOverride.candidateIndex == idx

            val combinedScore = when {
                isRealWordWinner -> 2.0 + realWordOverride.netGain * 0.10
                hasLmSignal -> dc.score * 0.45 + lmProb * 0.55
                else -> dc.score * 0.45
            }

            val boostedConfidence = when {
                isRealWordWinner -> {
                    (0.80 + (realWordOverride.netGain - realWordOverride.minNetGain) * 0.04)
                        .coerceIn(0.80, 0.96)
                }
                realWordOverride != null && dc.isExact -> {
                    // Typed word was proven contextually implausible by the LM; reflect that in confidence.
                    (0.20 + lmProb * 0.35).coerceIn(0.05, 0.50)
                }
                hasLmSignal && !isTypedWordValidInDict -> {
                    if (!dc.isPrefix) {
                        (dc.confidence * 0.65 + lmProb * 0.40).coerceIn(0.05, 0.99)
                    } else {
                        // Contextual prefix completion gets realistic confidence for MOST_LIKELY_WORD mode,
                        // while remaining non-auto-commit in conservative HIGH_CONFIDENCE_FIXES mode.
                        (dc.confidence * 0.55 + lmProb * 0.45).coerceIn(0.05, 0.92)
                    }
                }
                else -> dc.confidence
            }

            val autoCommit = isRealWordWinner || (
                !isTypedWordValidInDict &&
                    !dc.isExact &&
                    !dc.isPrefix &&
                    typedWord.length >= 2 &&
                    boostedConfidence >= 0.76
                )

            Pair(
                combinedScore,
                MyboardWordSuggestionCandidate(
                    text = dc.word,
                    confidence = boostedConfidence,
                    isEligibleForAutoCommit = autoCommit,
                    sourceProvider = sourceProvider,
                    isContextualRealWordOverride = isRealWordWinner,
                ),
            )
        }

        return fused
            .sortedByDescending { it.first }
            .take(maxCandidates)
            .map { it.second }
    }

    private data class RealWordOverrideMatch(
        val candidateIndex: Int,
        val netGain: Double,
        val minNetGain: Double,
    )

    private fun findContextualRealWordOverride(
        typedWord: String,
        precedingContext: String,
        dictCandidates: List<BilingualDictionaryEngine.DictCandidate>,
        lmLogProbs: FloatArray,
        scoredCount: Int,
    ): RealWordOverrideMatch? {
        if (typedWord.length < REAL_WORD_MIN_LENGTH) return null
        val contextWordCount = countWordsInCurrentSentence(precedingContext)
        if (contextWordCount < REAL_WORD_MIN_CONTEXT_WORDS) return null

        val maxTypedLogProb = if (contextWordCount == 1) {
            REAL_WORD_SINGLE_WORD_TYPED_MAX_LOG_PROB
        } else {
            REAL_WORD_TYPED_MAX_LOG_PROB
        }
        val minNetGain = if (contextWordCount == 1) {
            REAL_WORD_SINGLE_WORD_MIN_NET_GAIN
        } else {
            REAL_WORD_MIN_NET_GAIN
        }

        val typedIdx = dictCandidates.indexOfFirst { it.isExact || it.word == typedWord }
        if (typedIdx < 0 || typedIdx >= scoredCount) return null
        val typedLogProb = lmLogProbs[typedIdx].toDouble()
        if (typedLogProb <= UNSCORED_LOG_PROB_FLOOR) return null
        if (typedLogProb > maxTypedLogProb) return null

        var bestIdx = -1
        var bestChannelScore = Double.NEGATIVE_INFINITY
        var bestLogProb = Double.NEGATIVE_INFINITY
        var secondChannelScore = Double.NEGATIVE_INFINITY

        for (i in 0 until scoredCount) {
            if (i == typedIdx) continue
            val dc = dictCandidates[i]
            if (dc.isExact || dc.isPrefix) continue
            if (dc.word == typedWord) continue
            if (dc.editCost > REAL_WORD_MAX_EDIT_COST) continue
            val logProb = lmLogProbs[i].toDouble()
            if (logProb <= UNSCORED_LOG_PROB_FLOOR) continue

            val channelScore = logProb - REAL_WORD_EDIT_LAMBDA * dc.editCost
            if (channelScore > bestChannelScore) {
                secondChannelScore = bestChannelScore
                bestChannelScore = channelScore
                bestLogProb = logProb
                bestIdx = i
            } else if (channelScore > secondChannelScore) {
                secondChannelScore = channelScore
            }
        }

        if (bestIdx < 0) return null
        if (bestLogProb < REAL_WORD_CANDIDATE_MIN_LOG_PROB) return null
        val netGain = bestChannelScore - typedLogProb
        if (netGain < minNetGain) return null
        if (secondChannelScore > Double.NEGATIVE_INFINITY &&
            (bestChannelScore - secondChannelScore) < REAL_WORD_RUNNER_UP_MARGIN
        ) {
            return null
        }

        return RealWordOverrideMatch(
            candidateIndex = bestIdx,
            netGain = netGain,
            minNetGain = minNetGain,
        )
    }

    internal fun countWordsInCurrentSentence(precedingContext: String): Int {
        if (precedingContext.isBlank()) return 0
        var start = precedingContext.length - 1
        while (start >= 0) {
            val ch = precedingContext[start]
            if (ch == '.' || ch == '!' || ch == '?' || ch == '\n') {
                start++
                break
            }
            start--
        }
        if (start < 0) start = 0
        var count = 0
        var inWord = false
        for (i in start until precedingContext.length) {
            val ch = precedingContext[i]
            if (ch.isLetter()) {
                if (!inWord) {
                    count++
                    inWord = true
                }
            } else if (ch != '\'' && ch != '\u2019') {
                inWord = false
            }
        }
        return count
    }

    /**
     * E Ink stability helper: returns true only when the visible top-3 candidate labels or
     * auto-commit highlight flags actually changed.
     */
    fun hasVisibleTop3Changed(
        previous: List<SuggestionCandidate>,
        next: List<SuggestionCandidate>,
    ): Boolean {
        val prevTop = previous.take(3)
        val nextTop = next.take(3)
        if (prevTop.size != nextTop.size) return true
        for (i in prevTop.indices) {
            if (prevTop[i].text.toString() != nextTop[i].text.toString()) return true
            if (prevTop[i].isEligibleForAutoCommit != nextTop[i].isEligibleForAutoCommit) return true
        }
        return false
    }

    internal fun normalizedSoftmax(logProbs: FloatArray, count: Int, temperature: Double): DoubleArray {
        val out = DoubleArray(count)
        if (count == 0) return out
        var maxVal = Double.NEGATIVE_INFINITY
        for (i in 0 until count) {
            val v = logProbs[i].toDouble()
            if (v > -90.0 && v > maxVal) maxVal = v
        }
        if (maxVal == Double.NEGATIVE_INFINITY) return out
        var sum = 0.0
        for (i in 0 until count) {
            val v = logProbs[i].toDouble()
            if (v > -90.0) {
                val e = exp((v - maxVal) / temperature)
                out[i] = e
                sum += e
            }
        }
        if (sum > 0.0) {
            for (i in 0 until count) {
                out[i] /= sum
            }
        }
        return out
    }
}

/**
 * Hybrid live-typing [SuggestionProvider] combining:
 * 1. In-process fast bilingual DE+EN dictionary & typo corrector (<2 ms immediate candidates)
 * 2. Debounced (~90-120 ms) isolated `:ml` `llama.cpp` transformer for mid-word contextual
 *    candidate reranking and post-space next-word prediction
 * 3. E Ink top-3 diff suppression and strict password/incognito privacy & KV-cache clearing
 */
class MyboardTransformerSuggestionProvider(
    private val llmBackend: MyboardLlmBackend,
    private val configProvider: () -> MyboardAiRuntimeConfig,
    private val dictionaryLoader: suspend () -> BilingualDictionaryEngine?,
    private val onRefinedCandidates: (requestEpoch: Long, candidates: List<SuggestionCandidate>) -> Unit = { _, _ -> },
    private val personalLexiconStore: PersonalLexiconStore? = null,
    private val personalOverlay: PersonalLexiconOverlay? = personalLexiconStore?.overlay,
    ioDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : SuggestionProvider {

    constructor(
        context: Context,
        llmBackend: MyboardLlmBackend,
        configProvider: () -> MyboardAiRuntimeConfig,
        onRefinedCandidates: (requestEpoch: Long, candidates: List<SuggestionCandidate>) -> Unit,
        personalLexiconStore: PersonalLexiconStore? = null,
    ) : this(
        llmBackend = llmBackend,
        configProvider = configProvider,
        dictionaryLoader = {
            withContext(Dispatchers.IO) {
                personalLexiconStore?.ensureLoaded()
                val binStream = openAssetWithFallback(context, ASSET_BINARY_TRIE, ASSET_BINARY_TRIE_PLAIN)
                if (binStream != null) {
                    runCatching {
                        binStream.use { BilingualDictionaryEngine.fromBinaryStream(it) }
                    }.getOrNull()
                } else {
                    null
                } ?: run {
                    val deStream = openAssetWithFallback(context, ASSET_DE_DICT, ASSET_DE_DICT_PLAIN)
                    val enStream = openAssetWithFallback(context, ASSET_EN_DICT, ASSET_EN_DICT_PLAIN)
                    BilingualDictionaryEngine.fromGzipTsvStreams(deStream, enStream)
                }
            }
        },
        onRefinedCandidates = onRefinedCandidates,
        personalLexiconStore = personalLexiconStore,
        personalOverlay = personalLexiconStore?.overlay,
    )

    override val providerId: String = ProviderId

    private val scope = CoroutineScope(ioDispatcher + SupervisorJob())
    private val dictInitMutex = Mutex()
    @Volatile
    private var dictionary: BilingualDictionaryEngine? = null
    private val requestEpoch = AtomicLong(0L)
    private val learningSessionId = AtomicInteger(1)
    val touchTraceBuffer: TouchTraceBuffer = TouchTraceBuffer()
    @Volatile
    private var debounceJob: Job? = null
    @Volatile
    private var lastEmittedCandidates: List<SuggestionCandidate> = emptyList()

    override suspend fun create() {
        // Lightweight; heavy asset loading happens in preload()
    }

    override suspend fun preload(subtype: Subtype) {
        ensureDictionaryLoaded()
    }

    private suspend fun ensureDictionaryLoaded(): BilingualDictionaryEngine? {
        dictionary?.let {
            if (it.personalOverlay == null && personalOverlay != null) {
                it.personalOverlay = personalOverlay
            }
            return it
        }
        return dictInitMutex.withLock {
            dictionary?.let {
                if (it.personalOverlay == null && personalOverlay != null) {
                    it.personalOverlay = personalOverlay
                }
                return@withLock it
            }
            val loaded = runCatching { dictionaryLoader() }.getOrNull()
            if (loaded != null && personalOverlay != null) {
                loaded.personalOverlay = personalOverlay
            }
            dictionary = loaded
            loaded
        }
    }

    fun isValidWord(word: String, allowPossiblyOffensive: Boolean = false): Boolean {
        val dict = dictionary ?: return false
        return dict.isValidWord(word, allowPossiblyOffensive)
    }

    /**
     * Context-aware validity check for auto-commit gating: uses the detected language of
     * [precedingContext] and ignores obscure tail fragments below [BilingualDictionaryEngine.PROTECTED_WORD_MIN_FREQ].
     */
    fun isProtectedValidWord(
        word: String,
        precedingContext: String,
        allowPossiblyOffensive: Boolean = false,
    ): Boolean {
        val dict = dictionary ?: return false
        val languageBias = SentenceLanguageDetector.detect(precedingContext, dict)
        return dict.isProtectedValidWord(word, languageBias, allowPossiblyOffensive)
    }

    fun isCurrentEpoch(epoch: Long): Boolean = requestEpoch.get() == epoch

    /**
     * Immediately cancels any pending `:ml` work and clears the in-memory KV cache in `:ml`.
     */
    fun onPrivateSessionEntered() {
        requestEpoch.incrementAndGet()
        debounceJob?.cancel()
        debounceJob = null
        lastEmittedCandidates = emptyList()
        touchTraceBuffer.clear()
        llmBackend.clearKvCache()
    }

    /**
     * Cancels pending work and arms the `:ml` idle unload timer (default 60 s).
     */
    fun onFinishInputView() {
        requestEpoch.incrementAndGet()
        learningSessionId.incrementAndGet()
        debounceJob?.cancel()
        debounceJob = null
        lastEmittedCandidates = emptyList()
        touchTraceBuffer.clear()
        val idleMs = configProvider().idleUnloadSeconds.coerceAtLeast(5) * 1000L
        llmBackend.notifyIdle(idleMs)
    }

    /**
     * Advances the input session counter (called when switching fields) so implicit two-strike
     * personal word promotion requires deliberate reuse across distinct sessions.
     */
    fun onNewInputSession() {
        learningSessionId.incrementAndGet()
    }

    fun recordCandidateAccepted(candidate: SuggestionCandidate, isPrivate: Boolean) {
        if (isPrivate) return
        val config = configProvider()
        if (!config.enabled || !config.personalLearningEnabled) return
        val word = candidate.text.toString().trim()
        if (word.isEmpty()) return
        val dict = dictionary ?: return
        val inBase = dict.isValidInBaseDict(word, allowPossiblyOffensive = true)
        val session = learningSessionId.get()
        val isKeep = candidate.secondaryText?.toString() == AutoCommitRevertTracker.VERBATIM_KEEP_LABEL
        if (isKeep) {
            if (personalLexiconStore != null) {
                personalLexiconStore.recordExplicitKeep(word, alreadyInBaseDict = inBase, sessionId = session)
            } else {
                personalOverlay?.recordExplicitKeep(word, alreadyInBaseDict = inBase, sessionId = session)
            }
        } else if (inBase) {
            // Gently boost frequency of regularly accepted dictionary words
            if (personalLexiconStore != null) {
                personalLexiconStore.recordWordCommitted(word, alreadyInBaseDict = true, sessionId = session)
            } else {
                personalOverlay?.recordWordCommitted(word, alreadyInBaseDict = true, sessionId = session)
            }
        }
    }

    fun recordVerbatimWordCommitted(word: String, isPrivate: Boolean) {
        if (isPrivate) return
        val config = configProvider()
        if (!config.enabled || !config.personalLearningEnabled) return
        val clean = word.trim()
        if (clean.isEmpty()) return
        val dict = dictionary ?: return
        val inBase = dict.isValidInBaseDict(clean, allowPossiblyOffensive = true)
        val session = learningSessionId.get()
        if (personalLexiconStore != null) {
            personalLexiconStore.recordWordCommitted(clean, alreadyInBaseDict = inBase, sessionId = session)
        } else {
            personalOverlay?.recordWordCommitted(clean, alreadyInBaseDict = inBase, sessionId = session)
        }
    }

    fun recordAutoCommitReverted(originalWord: String, isPrivate: Boolean) {
        if (isPrivate) return
        val config = configProvider()
        if (!config.enabled || !config.personalLearningEnabled) return
        val clean = originalWord.trim()
        if (clean.isEmpty()) return
        val dict = dictionary ?: return
        val inBase = dict.isValidInBaseDict(clean, allowPossiblyOffensive = true)
        val session = learningSessionId.get()
        if (personalLexiconStore != null) {
            personalLexiconStore.recordAutoCommitReverted(clean, alreadyInBaseDict = inBase, sessionId = session)
        } else {
            personalOverlay?.recordAutoCommitReverted(clean, alreadyInBaseDict = inBase, sessionId = session)
        }
    }

    override suspend fun suggest(
        subtype: Subtype,
        content: K3Content,
        maxCandidateCount: Int,
        allowPossiblyOffensive: Boolean,
        isPrivateSession: Boolean,
    ): List<SuggestionCandidate> {
        val epoch = requestEpoch.incrementAndGet()
        debounceJob?.cancel()
        debounceJob = null

        // Mandatory privacy invariant: never suggest or retain KV state in password/incognito sessions.
        if (isPrivateSession) {
            lastEmittedCandidates = emptyList()
            llmBackend.clearKvCache()
            return emptyList()
        }

        val config = configProvider()
        if (!config.enabled) {
            lastEmittedCandidates = emptyList()
            return emptyList()
        }

        val parsed = MyboardTextContext.parse(content) ?: run {
            lastEmittedCandidates = emptyList()
            return emptyList()
        }

        val dict = ensureDictionaryLoaded()
        val layout = resolveLayout(subtype)
        val languageBias = SentenceLanguageDetector.detect(parsed.precedingContext, dict)

        // Cancel any pending idle unload while user is actively typing, and warm up lazily if needed.
        val activeModelPath = config.activeModelPath
        if (!activeModelPath.isNullOrBlank()) {
            llmBackend.cancelIdleUnload()
            if (!llmBackend.isReady()) {
                llmBackend.triggerLazyWarmup(
                    modelPath = activeModelPath,
                    nCtx = config.nCtx,
                    nThreads = config.nThreads,
                )
            }
        }

        if (parsed.currentWord.isNotEmpty()) {
            // Stage 1: Instant in-process DE+EN dictionary & typo suggestions (<2 ms), biased by sentence language
            // and refined with RAM-only spatial touch coordinates when aligned with the active word.
            val wordTouchTrace = touchTraceBuffer.snapshotForWord(parsed.currentWord)
            val dictCandidates = dict?.suggest(
                typedWord = parsed.currentWord,
                maxCandidates = maxCandidateCount.coerceAtLeast(16),
                allowPossiblyOffensive = allowPossiblyOffensive,
                layout = layout,
                sentenceStart = parsed.isSentenceStart,
                languageBias = languageBias,
                touchTrace = wordTouchTrace,
            ).orEmpty()

            val isTypedValid = dict?.isProtectedValidWord(
                word = parsed.currentWord,
                languageBias = languageBias,
                allowPossiblyOffensive = allowPossiblyOffensive,
            ) ?: false
            val immediate = CandidateScoreFusion.fuseMidWordCandidates(
                typedWord = parsed.currentWord,
                dictCandidates = dictCandidates,
                lmLogProbs = null,
                isTypedWordValidInDict = isTypedValid,
                sourceProvider = this,
                maxCandidates = maxCandidateCount,
                precedingContext = parsed.precedingContext,
            )
            lastEmittedCandidates = immediate

            // Stage 2: Debounced contextual prefix prediction + candidate reranking in `:ml`.
            val modelPath = activeModelPath
            if (!modelPath.isNullOrBlank() && (dictCandidates.isNotEmpty() || parsed.precedingContext.isNotBlank())) {
                val baseDictSlice = selectRerankSlice(parsed.currentWord, dictCandidates)
                debounceJob = scope.launch {
                    delay(config.debounceMs.coerceIn(0L, 500L))
                    if (requestEpoch.get() != epoch) return@launch
                    val loaded = llmBackend.ensureModelLoaded(
                        modelPath = modelPath,
                        nCtx = config.nCtx,
                        nThreads = config.nThreads,
                        useMmap = true,
                    )
                    if (!loaded || requestEpoch.get() != epoch) return@launch

                    val normalizedContext = normalizeLlmContext(parsed.precedingContext)
                    // Pull LLM's top contextual words starting with `currentWord` (e.g. "thinking about ha" -> "having")
                    // so contextually critical completions enter the rerank pool even if outside raw unigram top-8.
                    var llmPrefixWords = if (normalizedContext.isNotBlank()) {
                        llmBackend.predictPrefixWords(
                            contextBeforeWordUtf8 = normalizedContext,
                            prefixUtf8 = parsed.currentWord,
                            maxWords = MAX_LLM_PREFIX_CANDIDATES,
                            maxSubwordsPerWord = 2,
                        )
                    } else {
                        emptyList()
                    }
                    if (llmPrefixWords.isEmpty() && normalizedContext.isNotBlank() && !llmBackend.isReady() && requestEpoch.get() == epoch) {
                        if (llmBackend.ensureModelLoaded(modelPath, config.nCtx, config.nThreads, useMmap = true) &&
                            requestEpoch.get() == epoch
                        ) {
                            llmPrefixWords = llmBackend.predictPrefixWords(
                                contextBeforeWordUtf8 = normalizedContext,
                                prefixUtf8 = parsed.currentWord,
                                maxWords = MAX_LLM_PREFIX_CANDIDATES,
                                maxSubwordsPerWord = 2,
                            )
                        }
                    }
                    if (requestEpoch.get() != epoch) return@launch

                    val mergedPool = mergeDictAndLlmPrefixCandidates(
                        typedWord = parsed.currentWord,
                        dictCandidates = baseDictSlice,
                        llmPrefixWords = llmPrefixWords,
                        dict = dict,
                        layout = layout,
                        allowPossiblyOffensive = allowPossiblyOffensive,
                        sentenceStart = parsed.isSentenceStart,
                    )
                    if (mergedPool.isEmpty()) return@launch

                    var scores = llmBackend.scoreCandidates(
                        contextBeforeWordUtf8 = normalizedContext,
                        candidates = mergedPool.map { it.word },
                    )
                    if (scores == null && !llmBackend.isReady() && requestEpoch.get() == epoch) {
                        if (llmBackend.ensureModelLoaded(modelPath, config.nCtx, config.nThreads, useMmap = true) &&
                            requestEpoch.get() == epoch
                        ) {
                            scores = llmBackend.scoreCandidates(
                                contextBeforeWordUtf8 = normalizedContext,
                                candidates = mergedPool.map { it.word },
                            )
                        }
                    }
                    if (scores == null || requestEpoch.get() != epoch) return@launch

                    val fused = CandidateScoreFusion.fuseMidWordCandidates(
                        typedWord = parsed.currentWord,
                        dictCandidates = mergedPool,
                        lmLogProbs = scores,
                        isTypedWordValidInDict = isTypedValid,
                        sourceProvider = this@MyboardTransformerSuggestionProvider,
                        maxCandidates = maxCandidateCount,
                        precedingContext = parsed.precedingContext,
                    )
                    // E Ink diff suppression: emit only if visible top-3 candidates actually changed.
                    if (CandidateScoreFusion.hasVisibleTop3Changed(lastEmittedCandidates, fused)) {
                        lastEmittedCandidates = fused
                        onRefinedCandidates(epoch, fused)
                    }
                }
            }
            return immediate
        }

        // Post-space next-word prediction (never auto-committed).
        if (parsed.isPostSpace) {
            val modelPath = activeModelPath
            lastEmittedCandidates = emptyList()
            if (!modelPath.isNullOrBlank() && parsed.precedingContext.isNotBlank()) {
                debounceJob = scope.launch {
                    delay(config.debounceMs.coerceIn(0L, 500L))
                    if (requestEpoch.get() != epoch) return@launch
                    val loaded = llmBackend.ensureModelLoaded(
                        modelPath = modelPath,
                        nCtx = config.nCtx,
                        nThreads = config.nThreads,
                        useMmap = true,
                    )
                    if (!loaded || requestEpoch.get() != epoch) return@launch

                    val normalizedContext = normalizeLlmContext(parsed.precedingContext)
                    val maxWords = min(5, maxCandidateCount.coerceAtLeast(3))
                    var predicted = llmBackend.predictNextWords(
                        contextUtf8 = normalizedContext,
                        maxWords = maxWords,
                        maxSubwordsPerWord = 2,
                    )
                    if (predicted.isEmpty() && !llmBackend.isReady() && requestEpoch.get() == epoch) {
                        if (llmBackend.ensureModelLoaded(modelPath, config.nCtx, config.nThreads, useMmap = true) &&
                            requestEpoch.get() == epoch
                        ) {
                            predicted = llmBackend.predictNextWords(
                                contextUtf8 = normalizedContext,
                                maxWords = maxWords,
                                maxSubwordsPerWord = 2,
                            )
                        }
                    }
                    if (requestEpoch.get() != epoch) return@launch

                    val candidates = predicted
                        .filter { pred ->
                            allowPossiblyOffensive || isWordAllowed(dict, pred.word)
                        }
                        .map { pred ->
                            val display = if (parsed.isSentenceStart) {
                                GermanFolding.applyCaseStyle("", pred.word, sentenceStart = true)
                            } else {
                                pred.word
                            }
                            WordSuggestionCandidate(
                                text = display,
                                confidence = pred.probability.toDouble().coerceIn(0.10, 0.90),
                                // Next-word predictions are never auto-committed on Space.
                                isEligibleForAutoCommit = false,
                                sourceProvider = this@MyboardTransformerSuggestionProvider,
                            )
                        }
                    if (candidates.isNotEmpty() &&
                        CandidateScoreFusion.hasVisibleTop3Changed(lastEmittedCandidates, candidates)
                    ) {
                        lastEmittedCandidates = candidates
                        onRefinedCandidates(epoch, candidates)
                    }
                }
            }
            return emptyList()
        }

        lastEmittedCandidates = emptyList()
        return emptyList()
    }

    /**
     * Selects up to [MAX_RERANK_CANDIDATES] dictionary candidates for `:ml` scoring while ensuring
     * the exact typed word and top close physical-typo neighbors (`editCost <= REAL_WORD_MAX_EDIT_COST`)
     * are not crowded out by high-frequency prefix completions (e.g. `"mit"` -> `"mir"`).
     */
    private fun selectRerankSlice(
        typedWord: String,
        dictCandidates: List<BilingualDictionaryEngine.DictCandidate>,
    ): List<BilingualDictionaryEngine.DictCandidate> {
        if (dictCandidates.size <= MAX_RERANK_CANDIDATES) return dictCandidates
        val chosenIndices = LinkedHashSet<Int>(MAX_RERANK_CANDIDATES)
        // 1. Always keep exact typed word so LM can score it as baseline for real-word comparison.
        val exactIdx = dictCandidates.indexOfFirst { it.isExact || it.word == typedWord }
        if (exactIdx >= 0) chosenIndices.add(exactIdx)
        // 2. Reserve slots for top close non-prefix neighbors (adjacent-key slips, transpositions, umlauts).
        var closeCount = 0
        for (i in dictCandidates.indices) {
            if (closeCount >= MAX_CLOSE_NEIGHBOR_SLOTS || chosenIndices.size >= MAX_RERANK_CANDIDATES) break
            val dc = dictCandidates[i]
            if (!dc.isExact && !dc.isPrefix && dc.editCost <= CandidateScoreFusion.REAL_WORD_MAX_EDIT_COST) {
                if (chosenIndices.add(i)) closeCount++
            }
        }
        // 3. Fill remaining budget in original dictionary rank order.
        for (i in dictCandidates.indices) {
            if (chosenIndices.size >= MAX_RERANK_CANDIDATES) break
            chosenIndices.add(i)
        }
        return chosenIndices.sorted().map { dictCandidates[it] }
    }

    private fun mergeDictAndLlmPrefixCandidates(
        typedWord: String,
        dictCandidates: List<BilingualDictionaryEngine.DictCandidate>,
        llmPrefixWords: List<de.teamknowledge.myboard.llm.NextWordPrediction>,
        dict: BilingualDictionaryEngine?,
        layout: KeyProximity.Layout,
        allowPossiblyOffensive: Boolean,
        sentenceStart: Boolean,
    ): List<BilingualDictionaryEngine.DictCandidate> {
        if (llmPrefixWords.isEmpty()) return dictCandidates
        val merged = ArrayList<BilingualDictionaryEngine.DictCandidate>(dictCandidates.size + llmPrefixWords.size)
        val seenLower = HashSet<String>(dictCandidates.size + llmPrefixWords.size)
        for (dc in dictCandidates) {
            merged.add(dc)
            seenLower.add(dc.word.lowercase())
        }
        val typedLower = typedWord.lowercase()
        val typedStripped = GermanFolding.stripUmlauts(typedLower)
        for (pred in llmPrefixWords) {
            if (!allowPossiblyOffensive && !isWordAllowed(dict, pred.word)) continue
            val display = GermanFolding.applyCaseStyle(typedWord, pred.word, sentenceStart)
            val displayLower = display.lowercase()
            if (!seenLower.add(displayLower)) continue
            val dictFreq = dict?.getFrequency(display) ?: 0.5
            val displayStripped = GermanFolding.stripUmlauts(displayLower)
            val isStrictPrefix = displayStripped.startsWith(typedStripped) &&
                displayStripped.length > typedStripped.length
            val isExact = display == typedWord
            val actualEditCost = if (isExact) {
                0.0
            } else if (isStrictPrefix) {
                0.30
            } else {
                val dist = KeyProximity.weightedDamerauLevenshtein(
                    a = typedLower,
                    b = displayLower,
                    layout = layout,
                    maxCost = 1.40,
                )
                if (dist.isInfinite()) 0.85 else dist
            }
            val isTypoRescue = !isExact && !isStrictPrefix && actualEditCost <= 0.80
            val baseConfidence = if (isTypoRescue) {
                (0.60 + pred.probability.toDouble().coerceIn(0.0, 0.35) - 0.15 * actualEditCost).coerceIn(0.35, 0.90)
            } else {
                (0.45 + pred.probability.toDouble().coerceIn(0.0, 0.45)).coerceIn(0.35, 0.85)
            }
            merged.add(
                BilingualDictionaryEngine.DictCandidate(
                    word = display,
                    score = (0.45 + dictFreq * 0.25).coerceIn(0.35, 0.72),
                    confidence = baseConfidence,
                    editCost = actualEditCost,
                    isExact = isExact,
                    isPrefix = isStrictPrefix,
                    isAutoCommitCandidate = false,
                    deFreq = (dictFreq * 255).toInt(),
                    enFreq = (dictFreq * 255).toInt(),
                )
            )
        }
        return merged.take(MAX_MERGED_RERANK_CANDIDATES)
    }

    private fun isWordAllowed(dict: BilingualDictionaryEngine?, word: String): Boolean {
        if (personalOverlay?.isBlocked(word) == true) return false
        if (dict == null) return true
        // If word is in dictionary as offensive, isValidWord(..., allowPossiblyOffensive = false) is false
        // while isValidWord(..., allowPossiblyOffensive = true) is true.
        val validWithOff = dict.isValidWord(word, allowPossiblyOffensive = true)
        if (!validWithOff) return true
        return dict.isValidWord(word, allowPossiblyOffensive = false)
    }

    private fun normalizeLlmContext(context: String): String {
        return if ('\u00A0' in context) context.replace('\u00A0', ' ') else context
    }

    private fun resolveLayout(subtype: Subtype): KeyProximity.Layout {
        val lang = subtype.primaryLocale.language.lowercase()
        return if (lang == "en") KeyProximity.Layout.QWERTY else KeyProximity.Layout.QWERTZ
    }

    override suspend fun notifySuggestionAccepted(subtype: Subtype, candidate: SuggestionCandidate) {
        // Strictly offline, no disk logging of typed text.
    }

    override suspend fun notifySuggestionReverted(subtype: Subtype, candidate: SuggestionCandidate) {
        // Session suppression is tracked in-memory by AutoCommitRevertTracker.
    }

    override suspend fun removeSuggestion(subtype: Subtype, candidate: SuggestionCandidate): Boolean {
        val word = candidate.text.toString().trim()
        if (word.isEmpty()) return false
        if (candidate.secondaryText?.toString() == AutoCommitRevertTracker.VERBATIM_KEEP_LABEL) return false
        val store = personalLexiconStore
        val overlay = personalOverlay ?: return false
        val wasPersonal = overlay.isConfirmedPersonalWord(word)
        val inBase = dictionary?.isValidInBaseDict(word, allowPossiblyOffensive = true) == true
        return when {
            wasPersonal && !inBase -> {
                if (store != null) store.deleteWord(word) else overlay.deleteWord(word)
            }
            inBase -> {
                if (store != null) store.blockWord(word) else overlay.blockWord(word) != null
            }
            else -> {
                if (store != null) store.deleteWord(word) else overlay.deleteWord(word)
            }
        }
    }

    override suspend fun getListOfWords(subtype: Subtype): List<String> {
        return ensureDictionaryLoaded()?.allWords().orEmpty()
    }

    override suspend fun getFrequencyForWord(subtype: Subtype, word: String): Double {
        return ensureDictionaryLoaded()?.getFrequency(word) ?: 0.0
    }

    override suspend fun destroy() {
        debounceJob?.cancel()
        llmBackend.unloadModel()
    }

    companion object {
        const val ProviderId = "de.teamknowledge.myboard.nlp.transformer"
        const val ASSET_BINARY_TRIE = "myboard/dict/bilingual_dict.bin.gz"
        const val ASSET_BINARY_TRIE_PLAIN = "myboard/dict/bilingual_dict.bin"
        const val ASSET_DE_DICT = "myboard/dict/de_freq.tsv.gz"
        const val ASSET_DE_DICT_PLAIN = "myboard/dict/de_freq.tsv"
        const val ASSET_EN_DICT = "myboard/dict/en_freq.tsv.gz"
        const val ASSET_EN_DICT_PLAIN = "myboard/dict/en_freq.tsv"
        private const val MAX_RERANK_CANDIDATES = 10
        private const val MAX_CLOSE_NEIGHBOR_SLOTS = 4
        private const val MAX_LLM_PREFIX_CANDIDATES = 5
        private const val MAX_MERGED_RERANK_CANDIDATES = 14

        private fun openAssetWithFallback(
            context: Context,
            primaryPath: String,
            fallbackPath: String,
        ) = runCatching { context.assets.open(primaryPath) }.getOrNull()
            ?: runCatching { context.assets.open(fallbackPath) }.getOrNull()
    }
}
