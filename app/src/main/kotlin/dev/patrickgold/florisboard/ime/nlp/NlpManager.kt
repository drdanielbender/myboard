/*
 * Copyright (C) 2021-2025 The FlorisBoard Contributors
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

package dev.patrickgold.florisboard.ime.nlp

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.LruCache
import de.teamknowledge.myboard.asr.MyboardAsrClient
import de.teamknowledge.myboard.diagnostics.MyboardDiagnosticLog
import de.teamknowledge.myboard.llm.MyboardLlmClient
import de.teamknowledge.myboard.ml.CoordinatedLlmBackend
import de.teamknowledge.myboard.ml.MlResidencyPolicy
import de.teamknowledge.myboard.ml.MyboardMlResidencyCoordinator
import de.teamknowledge.myboard.nlp.AutoCommitDecision
import de.teamknowledge.myboard.nlp.AutoCommitMode
import de.teamknowledge.myboard.nlp.AutoCommitRevertTracker
import de.teamknowledge.myboard.nlp.CandidateScoreFusion
import de.teamknowledge.myboard.nlp.MyboardAiRuntimeConfig
import de.teamknowledge.myboard.nlp.PersonalLexiconStore
import de.teamknowledge.myboard.nlp.SpatialKeyGeometry
import de.teamknowledge.myboard.nlp.MyboardModelRepository
import de.teamknowledge.myboard.nlp.MyboardPrivacyGate
import de.teamknowledge.myboard.nlp.MyboardSuggestionBridge
import de.teamknowledge.myboard.nlp.MyboardTextContext
import de.teamknowledge.myboard.nlp.MyboardTransformerSuggestionProvider
import de.teamknowledge.myboard.nlp.SmartbarSwitchPolicy
import de.teamknowledge.myboard.settings.MyboardAiPreferenceStore
import de.teamknowledge.myboard.voice.MyboardAsrModelRepository
import de.teamknowledge.myboard.voice.MyboardAudioRecorder
import de.teamknowledge.myboard.voice.MyboardMicPermissionActivity
import de.teamknowledge.myboard.voice.MyboardVoiceBridge
import de.teamknowledge.myboard.voice.MyboardVoiceController
import de.teamknowledge.myboard.voice.MyboardVoiceEditorBridge
import de.teamknowledge.myboard.voice.MyboardVoiceRuntimeConfig
import de.teamknowledge.myboard.voice.VoiceToggleResult
import dev.patrickgold.florisboard.FlorisImeService
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.clipboardManager
import dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardItem
import dev.patrickgold.florisboard.ime.clipboard.provider.ItemType
import dev.patrickgold.florisboard.ime.core.Subtype
import dev.patrickgold.florisboard.ime.media.emoji.EmojiSuggestionProvider
import dev.patrickgold.florisboard.ime.nlp.latin.LatinLanguageProvider
import dev.patrickgold.florisboard.ime.text.key.KeyVariation
import dev.patrickgold.florisboard.inferFlorisApplication
import dev.patrickgold.florisboard.lib.util.NetworkUtils
import dev.patrickgold.florisboard.subtypeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.florisboard.lib.kotlin.guardedByLock
import org.florisboard.lib.kotlin.collectLatestIn
import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3TextRange
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.properties.Delegates

private const val BLANK_STR_PATTERN = "^\\s*$"

class NlpManager(context: Context) {
    private val blankStrRegex = Regex(BLANK_STR_PATTERN)

    private val prefs by FlorisPreferenceStore
    private val myboardAiPrefs by MyboardAiPreferenceStore
    val appContext = context.inferFlorisApplication()
    val imeController = appContext.imeController
    private val clipboardManager by context.clipboardManager()
    private val subtypeManager by context.subtypeManager()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val clipboardSuggestionProvider = ClipboardSuggestionProvider(context)
    private val emojiSuggestionProvider = EmojiSuggestionProvider(context)
    val myboardDiagnosticLog = MyboardDiagnosticLog(
        context = context,
        isPrivacySuppressed = {
            isCurrentSessionPrivate() || runCatching { myboardVoiceController.isPrivateSessionActive }.getOrDefault(false)
        },
    )
    val myboardLlmClient = MyboardLlmClient(context)
    val myboardAsrClient = MyboardAsrClient(
        context = context,
        diagnosticObserver = myboardDiagnosticLog::recordRaw,
    )
    private val myboardModelRepo = MyboardModelRepository(context)
    private val myboardAsrRepo = MyboardAsrModelRepository(context)
    val myboardPersonalLexiconStore = PersonalLexiconStore(context)
    private val autoCommitRevertTracker = AutoCommitRevertTracker()
    val myboardMlResidencyCoordinator: MyboardMlResidencyCoordinator = MyboardMlResidencyCoordinator(
        llmBackend = myboardLlmClient,
        asrBackend = myboardAsrClient,
        totalRamBytes = MyboardMlResidencyCoordinator.detectTotalRamBytes(context),
        policyProvider = {
            MlResidencyPolicy.fromPref(runCatching { myboardAiPrefs.mlResidencyPolicy.get() }.getOrNull())
        },
        isVoiceSessionActive = { myboardVoiceController.isSessionActive },
        onDiagnostic = myboardDiagnosticLog::recordRaw,
    )
    val myboardVoiceController: MyboardVoiceController = MyboardVoiceController(
        asrBackend = myboardAsrClient,
        audioSource = MyboardAudioRecorder(
            context = appContext,
            diagnosticSink = myboardDiagnosticLog,
        ),
        residencyCoordinator = myboardMlResidencyCoordinator,
        configProvider = ::snapshotMyboardVoiceConfig,
        hasMicPermission = { MyboardMicPermissionActivity.hasMicPermission(appContext) },
        requestMicPermission = { MyboardMicPermissionActivity.launch(appContext) },
        openVoiceSettings = {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("ui://florisboard/settings/myboard-voice")).apply {
                setPackage(appContext.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            if (runCatching { appContext.startActivity(intent) }.isFailure) {
                FlorisImeService.launchSettings()
            }
        },
        diagnosticSink = myboardDiagnosticLog,
    )
    val myboardTransformerProvider: MyboardTransformerSuggestionProvider = MyboardTransformerSuggestionProvider(
        context = context,
        llmBackend = CoordinatedLlmBackend(myboardLlmClient) { myboardMlResidencyCoordinator },
        configProvider = ::snapshotMyboardAiConfig,
        onRefinedCandidates = { epoch, refined ->
            if (!isCurrentSessionPrivate() && myboardTransformerProvider.isCurrentEpoch(epoch)) {
                val reqTime = SystemClock.uptimeMillis()
                scope.launch {
                    internalSuggestionsGuard.withLock {
                        if (myboardTransformerProvider.isCurrentEpoch(epoch) && internalSuggestions.first <= reqTime) {
                            internalSuggestions = reqTime to refined
                        }
                    }
                }
            }
        },
        personalLexiconStore = myboardPersonalLexiconStore,
    )
    private val providers = guardedByLock {
        mapOf(
            LatinLanguageProvider.ProviderId to ProviderInstanceWrapper(LatinLanguageProvider(context)),
            MyboardTransformerSuggestionProvider.ProviderId to ProviderInstanceWrapper(myboardTransformerProvider),
            //HanShapeBasedLanguageProvider.ProviderId to ProviderInstanceWrapper(HanShapeBasedLanguageProvider(context)),
        )
    }
    // lock unnecessary because values constant
    private val providersForceSuggestionOn = mutableMapOf<String, Boolean>()

    private val internalSuggestionsGuard = Mutex()
    private var internalSuggestions by Delegates.observable(SystemClock.uptimeMillis() to listOf<SuggestionCandidate>()) { _, _, _ ->
        scope.launch { assembleCandidates() }
    }

    private val _activeCandidatesFlow = MutableStateFlow(listOf<SuggestionCandidate>())
    val activeCandidatesFlow = _activeCandidatesFlow.asStateFlow()
    inline var activeCandidates
        get() = activeCandidatesFlow.value
        private set(v) {
            _activeCandidatesFlow.value = v
        }

    val debugOverlaySuggestionsInfos = LruCache<Long, Pair<String, SpellingResult>>(10)
    var debugOverlayVersion = MutableStateFlow(0)

    init {
        clipboardManager.primaryClipFlow.collectLatestIn(scope) {
            assembleCandidates()
        }
        prefs.suggestion.enabled.asFlow().collectLatestIn(scope) {
            assembleCandidates()
        }
        prefs.clipboard.suggestionEnabled.asFlow().collectLatestIn(scope) {
            assembleCandidates()
        }
        prefs.emoji.suggestionEnabled.asFlow().collectLatestIn(scope) {
            assembleCandidates()
        }
        subtypeManager.activeSubtypeFlow.collectLatestIn(scope) { subtype ->
            preload(subtype)
        }
        myboardAiPrefs.enabled.asFlow().collectLatestIn(scope) {
            assembleCandidates()
        }
        myboardAiPrefs.autoCommitEnabled.asFlow().collectLatestIn(scope) {
            assembleCandidates()
        }
        myboardAiPrefs.autoAcceptMostLikelyWord.asFlow().collectLatestIn(scope) {
            assembleCandidates()
        }
        imeController.myboardSuggestionBridge = createMyboardSuggestionBridge()
        imeController.myboardVoiceBridge = createMyboardVoiceBridge()
        myboardVoiceController.attachEditorBridge(createMyboardVoiceEditorBridge())
        scope.launch {
            MyboardMicPermissionActivity.permissionResults.collect { granted ->
                val snap = imeController.snapshotState()
                myboardVoiceController.onMicPermissionResult(
                    granted = granted,
                    isPasswordField = MyboardPrivacyGate.isPasswordField(
                        snap.flags.keyVariation,
                        snap.editor.info.inputAttributes.variation,
                    ),
                    isIncognitoMode = snap.flags.isIncognitoMode,
                )
            }
        }
        scope.launch {
            myboardTransformerProvider.preload(subtypeManager.activeSubtype)
        }
    }

    private fun isCurrentSessionPrivate(): Boolean {
        return MyboardPrivacyGate.isPrivateOrSensitive(imeController.snapshotState())
    }

    private fun snapshotMyboardAiConfig(): MyboardAiRuntimeConfig {
        val activeName = runCatching { myboardAiPrefs.activeModelFileName.get() }.getOrDefault("")
        val modelPath = if (activeName.isNotBlank()) {
            myboardModelRepo.getModelFile(activeName)?.absolutePath
        } else {
            null
        }
        return MyboardAiRuntimeConfig(
            enabled = runCatching { myboardAiPrefs.enabled.get() }.getOrDefault(true),
            activeModelPath = modelPath,
            autoCommitEnabled = runCatching { myboardAiPrefs.autoCommitEnabled.get() }.getOrDefault(true),
            autoAcceptMostLikelyWord = runCatching { myboardAiPrefs.autoAcceptMostLikelyWord.get() }.getOrDefault(false),
            personalLearningEnabled = runCatching { myboardAiPrefs.personalLearningEnabled.get() }.getOrDefault(false),
            nThreads = runCatching { myboardAiPrefs.threads.get() }.getOrDefault(2),
            nCtx = runCatching { myboardAiPrefs.contextTokens.get() }.getOrDefault(256),
            idleUnloadSeconds = runCatching { myboardAiPrefs.idleUnloadSeconds.get() }.getOrDefault(60),
            debounceMs = runCatching { myboardAiPrefs.debounceMs.get().toLong() }.getOrDefault(105L),
        )
    }

    private fun snapshotMyboardVoiceConfig(): MyboardVoiceRuntimeConfig {
        val activeId = runCatching { myboardAiPrefs.activeAsrModelId.get() }.getOrDefault("")
        val bundle = (if (activeId.isNotBlank()) myboardAsrRepo.getModel(activeId) else null)
            ?: myboardAsrRepo.listModels().firstOrNull()
        return MyboardVoiceRuntimeConfig(
            enabled = runCatching { myboardAiPrefs.voiceEnabled.get() }.getOrDefault(true),
            activeBundle = bundle?.spec,
            numThreads = runCatching { myboardAiPrefs.voiceThreads.get() }.getOrDefault(2),
            idleUnloadSeconds = runCatching { myboardAiPrefs.voiceIdleUnloadSeconds.get() }.getOrDefault(30),
            autoStopSilenceSeconds = runCatching { myboardAiPrefs.voiceAutoStopSilenceSeconds.get() }.getOrDefault(8),
            vadMinSilenceMs = runCatching { myboardAiPrefs.voiceVadMinSilenceMs.get() }.getOrDefault(350),
            languageHint = runCatching { myboardAiPrefs.voiceLanguageHint.get() }.getOrDefault("auto"),
        )
    }

    private fun createMyboardVoiceBridge(): MyboardVoiceBridge = object : MyboardVoiceBridge {
        override fun toggleVoiceDictation(isPasswordField: Boolean, isIncognitoMode: Boolean): Boolean {
            return myboardVoiceController.toggleDictation(
                isPasswordField = isPasswordField,
                isIncognitoMode = isIncognitoMode,
            ) == VoiceToggleResult.HANDLED
        }

        override fun onPasswordFieldEntered() {
            myboardVoiceController.onInputViewFinishedOrPasswordEntered(isPasswordField = true)
        }

        override fun onFinishInputView() {
            myboardVoiceController.onInputViewFinishedOrPasswordEntered(isPasswordField = false)
        }
    }

    private fun createMyboardVoiceEditorBridge(): MyboardVoiceEditorBridge = object : MyboardVoiceEditorBridge {
        override fun getTextBeforeCursor(): CharSequence =
            imeController.snapshotState().content.surroundingText.textBefore

        override fun getCursorOffset(): Int =
            imeController.snapshotState().content.selection.min

        override fun commitVoiceText(text: String): Boolean =
            imeController.commitVoiceText(text)

        override fun undoVoiceText(charsToDelete: Int): Boolean =
            imeController.undoVoiceText(charsToDelete)
    }

    fun clearMlKvCache() {
        myboardTransformerProvider.onPrivateSessionEntered()
    }

    fun onFinishInputView() {
        clearSuggestions()
        myboardTransformerProvider.onFinishInputView()
    }

    private fun createMyboardSuggestionBridge(): MyboardSuggestionBridge = object : MyboardSuggestionBridge {
        override fun onContentChanged(content: K3Content, isPrivate: Boolean) {
            if (isPrivate) {
                clearSuggestions()
                clearMlKvCache()
                return
            }
            if (!isSuggestionOn()) {
                if (activeCandidates.isNotEmpty()) clearSuggestions()
                return
            }
            suggest(subtypeManager.activeSubtype, content)
        }

        override fun onPrivateSessionEntered() {
            clearSuggestions()
            clearMlKvCache()
        }

        override fun onFinishInputView() {
            this@NlpManager.onFinishInputView()
        }

        override fun evaluateAutoCommit(content: K3Content, isPrivate: Boolean): AutoCommitDecision? {
            if (isPrivate || !isSuggestionOn()) return null
            if (imeController.snapshotState().flags.keyVariation == KeyVariation.EMAIL_ADDRESS) return null
            val config = snapshotMyboardAiConfig()
            val mode = config.autoCommitMode
            if (!config.enabled || mode == AutoCommitMode.OFF) return null
            val parsed = MyboardTextContext.parse(content) ?: return null
            if (parsed.currentWord.isEmpty() || parsed.isCursorInsideWord) return null
            val allowOffensive = !prefs.suggestion.blockPossiblyOffensive.get()
            val isValid = myboardTransformerProvider.isProtectedValidWord(
                word = parsed.currentWord,
                precedingContext = parsed.precedingContext,
                allowPossiblyOffensive = allowOffensive,
            )
            val chosen = autoCommitRevertTracker.selectAutoCommitCandidate(
                typedWord = parsed.currentWord,
                candidates = activeCandidates,
                isTypedWordValidInDict = isValid,
                autoCommitEnabled = config.autoCommitEnabled,
                mode = mode,
                precedingContext = parsed.precedingContext,
            ) ?: return null
            return AutoCommitDecision(
                originalWord = parsed.currentWord,
                committedWord = chosen.text.toString(),
                candidate = chosen,
            )
        }

        override fun recordAutoCommit(
            originalWord: String,
            committedWord: String,
            trailingSeparator: String,
            endCursorOffset: Int,
            candidate: SuggestionCandidate,
        ) {
            autoCommitRevertTracker.recordAutoCommit(
                originalWord = originalWord,
                committedWord = committedWord,
                trailingSeparator = trailingSeparator,
                endCursorOffset = endCursorOffset,
                candidate = candidate,
            )
        }

        override fun consumeBackspaceRevert(content: K3Content): AutoCommitRevertTracker.RevertAction? {
            return autoCommitRevertTracker.consumeRevert(content)
        }

        override fun clearPendingRevert() {
            autoCommitRevertTracker.clearPendingRevert()
        }

        override fun resetAutoCommitSession() {
            autoCommitRevertTracker.resetSession()
            myboardTransformerProvider.onNewInputSession()
        }

        override fun notifyCandidateAccepted(candidate: SuggestionCandidate, isPrivate: Boolean) {
            if (candidate.secondaryText?.toString() == AutoCommitRevertTracker.VERBATIM_KEEP_LABEL) {
                autoCommitRevertTracker.suppressWord(candidate.text.toString())
            }
            if (!isPrivate && !isCurrentSessionPrivate()) {
                myboardTransformerProvider.recordCandidateAccepted(candidate, isPrivate = false)
            }
            scope.launch {
                candidate.sourceProvider?.notifySuggestionAccepted(subtypeManager.activeSubtype, candidate)
            }
        }

        override fun notifyCandidateReverted(
            candidate: SuggestionCandidate,
            originalWord: String,
            isPrivate: Boolean,
        ) {
            if (!isPrivate && !isCurrentSessionPrivate() && originalWord.isNotEmpty()) {
                myboardTransformerProvider.recordAutoCommitReverted(originalWord, isPrivate = false)
            }
            scope.launch {
                candidate.sourceProvider?.notifySuggestionReverted(subtypeManager.activeSubtype, candidate)
            }
        }

        override fun onWordCommitted(content: K3Content, isPrivate: Boolean) {
            myboardTransformerProvider.touchTraceBuffer.clear()
            if (isPrivate || isCurrentSessionPrivate()) return
            val parsed = MyboardTextContext.parse(content) ?: return
            if (parsed.currentWord.isNotEmpty() && !parsed.isCursorInsideWord) {
                myboardTransformerProvider.recordVerbatimWordCommitted(parsed.currentWord, isPrivate = false)
            }
        }

        override fun onSpatialKeyTap(
            char: Char,
            normX: Float,
            normY: Float,
            geometry: SpatialKeyGeometry?,
            isPrivate: Boolean,
        ) {
            myboardTransformerProvider.touchTraceBuffer.recordTap(
                char = char,
                normX = normX,
                normY = normY,
                geometry = geometry,
                isPrivate = isPrivate || isCurrentSessionPrivate(),
            )
        }

        override fun onSpatialBackspace() {
            myboardTransformerProvider.touchTraceBuffer.recordBackspace()
        }

        override fun clearSpatialTrace() {
            myboardTransformerProvider.touchTraceBuffer.clear()
        }
    }

    /**
     * Gets the punctuation rule from the currently active subtype and returns it. Falls back to a default one if the
     * subtype does not exist or defines an invalid punctuation rule.
     *
     * @return The punctuation rule or a fallback.
     */
    fun getActivePunctuationRule(): PunctuationRule {
        return getPunctuationRule(subtypeManager.activeSubtype)
    }

    /**
     * Gets the punctuation rule from the given subtype and returns it. Falls back to a default one if the subtype does
     * not exist or defines an invalid punctuation rule.
     *
     * @return The punctuation rule or a fallback.
     */
    fun getPunctuationRule(subtype: Subtype): PunctuationRule {
        return PunctuationRule.Fallback
    }

    private suspend fun getSpellingProvider(subtype: Subtype): SpellingProvider {
        return providers.withLock { it[subtype.nlpProviders.spelling] }?.provider as? SpellingProvider
            ?: FallbackNlpProvider
    }

    private suspend fun getSuggestionProvider(subtype: Subtype): SuggestionProvider {
        val aiEnabled = runCatching { myboardAiPrefs.enabled.get() }.getOrDefault(true)
        if (aiEnabled && subtype.nlpProviders.suggestion == LatinLanguageProvider.ProviderId) {
            return myboardTransformerProvider
        }
        return providers.withLock { it[subtype.nlpProviders.suggestion] }?.provider as? SuggestionProvider
            ?: FallbackNlpProvider
    }

    fun preload(subtype: Subtype) {
        scope.launch {
            emojiSuggestionProvider.preload(subtype)
            providers.withLock { providers ->
                subtype.nlpProviders.forEach { _, providerId ->
                    providers[providerId]?.let { provider ->
                        provider.createIfNecessary()
                        provider.preload(subtype)
                    }
                }
            }
        }
    }

    /**
     * Spell wrapper helper which calls the spelling provider and returns the result. Coroutine management must be done
     * by the source spell checker service.
     */
    suspend fun spell(
        subtype: Subtype,
        word: String,
        precedingWords: List<String>,
        followingWords: List<String>,
        maxSuggestionCount: Int,
    ): SpellingResult {
        return getSpellingProvider(subtype).spell(
            subtype = subtype,
            word = word,
            precedingWords = precedingWords,
            followingWords = followingWords,
            maxSuggestionCount = maxSuggestionCount,
            allowPossiblyOffensive = !prefs.suggestion.blockPossiblyOffensive.get(),
            isPrivateSession = isCurrentSessionPrivate(),
        )
    }

    suspend fun determineLocalComposing(
        textBeforeSelection: CharSequence, breakIterators: BreakIteratorGroup, localLastCommitPosition: Int
    ): K3TextRange {
        return getSuggestionProvider(subtypeManager.activeSubtype).determineLocalComposing(
            subtypeManager.activeSubtype, textBeforeSelection, breakIterators, localLastCommitPosition
        )
    }

    fun providerForcesSuggestionOn(subtype: Subtype): Boolean {
        // Using a cache because I have no idea how fast the runBlocking is
        return providersForceSuggestionOn.getOrPut(subtype.nlpProviders.suggestion) {
            runBlocking {
                getSuggestionProvider(subtype).forcesSuggestionOn
            }
        }
    }

    fun isSuggestionOn(): Boolean =
        prefs.suggestion.enabled.get()
            || runCatching { myboardAiPrefs.enabled.get() }.getOrDefault(false)
            || prefs.emoji.suggestionEnabled.get()
            || providerForcesSuggestionOn(subtypeManager.activeSubtype)

    fun suggest(subtype: Subtype, content: K3Content) {
        val reqTime = SystemClock.uptimeMillis()
        val isPrivate = isCurrentSessionPrivate()
        if (isPrivate) {
            myboardTransformerProvider.onPrivateSessionEntered()
            clearSuggestions()
            return
        }
        scope.launch {
            val emojiSuggestions = when {
                prefs.emoji.suggestionEnabled.get() -> {
                    emojiSuggestionProvider.suggest(
                        subtype = subtype,
                        content = content,
                        maxCandidateCount = prefs.emoji.suggestionCandidateMaxCount.get(),
                        allowPossiblyOffensive = !prefs.suggestion.blockPossiblyOffensive.get(),
                        isPrivateSession = isPrivate,
                    )
                }
                else -> emptyList()
            }
            val suggestions = when {
                emojiSuggestions.isNotEmpty() && prefs.emoji.suggestionType.get().prefix.isNotEmpty() -> {
                    emptyList()
                }
                else -> {
                    getSuggestionProvider(subtype).suggest(
                        subtype = subtype,
                        content = content,
                        maxCandidateCount = 8,
                        allowPossiblyOffensive = !prefs.suggestion.blockPossiblyOffensive.get(),
                        isPrivateSession = isPrivate,
                    )
                }
            }
            internalSuggestionsGuard.withLock {
                if (internalSuggestions.first <= reqTime) {
                    internalSuggestions = reqTime to buildList {
                        addAll(emojiSuggestions)
                        addAll(suggestions)
                    }
                }
            }
        }
    }

    fun suggestDirectly(suggestions: List<SuggestionCandidate>) {
        val reqTime = SystemClock.uptimeMillis()
        runBlocking {
            internalSuggestions = reqTime to suggestions
        }
    }

    fun clearSuggestions() {
        val reqTime = SystemClock.uptimeMillis()
        runBlocking {
            internalSuggestions = reqTime to emptyList()
        }
    }

    fun getAutoCommitCandidate(): SuggestionCandidate? {
        return activeCandidates.firstOrNull { it.isEligibleForAutoCommit }
    }

    fun removeSuggestion(subtype: Subtype, candidate: SuggestionCandidate): Boolean {
        return runBlocking { candidate.sourceProvider?.removeSuggestion(subtype, candidate) == true }.also { result ->
            if (result) {
                scope.launch {
                    // Need to re-trigger the suggestions algorithm
                    if (candidate is ClipboardSuggestionCandidate) {
                        assembleCandidates()
                    } else {
                        suggest(subtypeManager.activeSubtype, imeController.snapshotState().content)
                    }
                }
            }
        }
    }

    fun getListOfWords(subtype: Subtype): List<String> {
        return runBlocking { getSuggestionProvider(subtype).getListOfWords(subtype) }
    }

    fun getFrequencyForWord(subtype: Subtype, word: String): Double {
        return runBlocking { getSuggestionProvider(subtype).getFrequencyForWord(subtype, word) }
    }

    private fun assembleCandidates() {
        runBlocking {
            val isPrivate = isCurrentSessionPrivate()
            val rawCandidates = when {
                isPrivate -> emptyList()
                isSuggestionOn() -> {
                    clipboardSuggestionProvider.suggest(
                        subtype = Subtype.DEFAULT,
                        content = imeController.snapshotState().content,
                        maxCandidateCount = 8,
                        allowPossiblyOffensive = !prefs.suggestion.blockPossiblyOffensive.get(),
                        isPrivateSession = isPrivate,
                    ).ifEmpty {
                        buildList {
                            internalSuggestionsGuard.withLock {
                                addAll(internalSuggestions.second)
                            }
                        }
                    }
                }
                else -> emptyList()
            }
            val candidates = annotateAutoCommitHighlight(rawCandidates)
            val previous = activeCandidates
            val visibleChanged = CandidateScoreFusion.hasVisibleTop3Changed(previous, candidates) ||
                previous.isEmpty() != candidates.isEmpty()
            if (visibleChanged) {
                activeCandidates = candidates
                autoExpandCollapseSmartbarActions(candidates, NlpInlineAutofill.suggestions.value)
            }
        }
    }

    private fun annotateAutoCommitHighlight(candidates: List<SuggestionCandidate>): List<SuggestionCandidate> {
        if (candidates.isEmpty()) return candidates
        val config = snapshotMyboardAiConfig()
        val snapshot = imeController.snapshotState()
        val parsed = MyboardTextContext.parse(snapshot.content)
        val effectiveMode = if (
            snapshot.flags.keyVariation == KeyVariation.EMAIL_ADDRESS ||
            parsed?.isCursorInsideWord == true
        ) {
            AutoCommitMode.OFF
        } else {
            config.autoCommitMode
        }
        val typedWord = parsed?.currentWord.orEmpty()
        val precedingContext = parsed?.precedingContext.orEmpty()
        val allowOffensive = !prefs.suggestion.blockPossiblyOffensive.get()
        val isValid = typedWord.isNotEmpty() && myboardTransformerProvider.isProtectedValidWord(
            word = typedWord,
            precedingContext = precedingContext,
            allowPossiblyOffensive = allowOffensive,
        )
        return autoCommitRevertTracker.annotateHighlight(
            typedWord = typedWord,
            candidates = candidates,
            isTypedWordValidInDict = isValid,
            mode = effectiveMode,
            precedingContext = precedingContext,
        )
    }

    fun autoExpandCollapseSmartbarActions(list1: List<*>?, list2: List<*>?) {
        if (!prefs.smartbar.enabled.get()) {// || !prefs.smartbar.sharedActionsAutoExpandCollapse.get()) {
            return
        }
        val effectiveList1 = list1 ?: activeCandidates
        val isSelection = imeController.snapshotState().content.selection.isNotCollapsed()
        val hasSuggestions = effectiveList1.isNotEmpty() || !list2.isNullOrEmpty()
        val userUnfolded = runCatching { myboardAiPrefs.smartbarActionsUserUnfolded.get() }.getOrDefault(false)
        val isExpanded = SmartbarSwitchPolicy.shouldShowSharedActions(
            userUnfolded = userUnfolded,
            hasSuggestions = hasSuggestions,
            hasSelection = isSelection,
        )
        scope.launch {
            prefs.smartbar.sharedActionsExpandWithAnimation.set(false)
            prefs.smartbar.sharedActionsExpanded.set(isExpanded)
        }
    }

    fun addToDebugOverlay(word: String, info: SpellingResult) {
        debugOverlaySuggestionsInfos.put(System.currentTimeMillis(), word to info)
        debugOverlayVersion.update { it + 1 }
    }

    fun clearDebugOverlay() {
        debugOverlaySuggestionsInfos.evictAll()
        debugOverlayVersion.update { it + 1 }
    }

    private class ProviderInstanceWrapper(val provider: NlpProvider) {
        private var isInstanceAlive = AtomicBoolean(false)

        suspend fun createIfNecessary() {
            if (!isInstanceAlive.getAndSet(true)) provider.create()
        }

        suspend fun preload(subtype: Subtype) {
            provider.preload(subtype)
        }

        suspend fun destroyIfNecessary() {
            if (isInstanceAlive.getAndSet(true)) provider.destroy()
        }
    }

    inner class ClipboardSuggestionProvider internal constructor(private val context: Context) : SuggestionProvider {
        private var lastClipboardItemId: Long = -1

        override val providerId = "org.florisboard.nlp.providers.clipboard"

        override suspend fun create() {
            // Do nothing
        }

        override suspend fun preload(subtype: Subtype) {
            // Do nothing
        }

        override suspend fun suggest(
            subtype: Subtype,
            content: K3Content,
            maxCandidateCount: Int,
            allowPossiblyOffensive: Boolean,
            isPrivateSession: Boolean,
        ): List<SuggestionCandidate> {
            // Check if enabled
            if (!prefs.clipboard.suggestionEnabled.get()) return emptyList()

            val text = buildString {
                // TODO hack
                append(content.surroundingText.textBefore)
                append(content.surroundingText.textSelected)
                append(content.surroundingText.textAfter)
            }
            val currentItem = validateClipboardItem(clipboardManager.primaryClip, lastClipboardItemId, text)
                ?: return emptyList()

            return buildList {
                val now = System.currentTimeMillis()
                if ((now - currentItem.creationTimestampMs) < prefs.clipboard.suggestionTimeout.get() * 1000) {
                    add(
                        ClipboardSuggestionCandidate(
                            currentItem,
                            sourceProvider = this@ClipboardSuggestionProvider,
                            context = context,
                            showSensitive = prefs.clipboard.historyShowSensitiveEnabled.get(),
                        )
                    )
                    if (currentItem.isSensitive) {
                        return@buildList
                    }
                    if (currentItem.type == ItemType.TEXT) {
                        val text = currentItem.stringRepresentation()
                        val matches = buildList {
                            addAll(NetworkUtils.getEmailAddresses(text))
                            addAll(NetworkUtils.getUrls(text))
                            addAll(NetworkUtils.getPhoneNumbers(text))
                        }
                        matches.forEachIndexed { i, match ->
                            val isUniqueMatch = matches.subList(0, i).all { prevMatch ->
                                prevMatch.value != match.value && prevMatch.range.intersect(match.range).isEmpty()
                            }
                            if (match.value != text && isUniqueMatch) {
                                add(ClipboardSuggestionCandidate(
                                    clipboardItem = currentItem.copy(
                                        // TODO: adjust regex of phone number so we don't need to manually strip the
                                        //  parentheses from the match results
                                        text = if (match.value.startsWith("(") && match.value.endsWith(")")) {
                                            match.value.substring(1, match.value.length - 1)
                                        } else {
                                            match.value
                                        }
                                    ),
                                    sourceProvider = this@ClipboardSuggestionProvider,
                                    context = context,
                                ))
                            }
                        }
                    }
                }
            }
        }

        override suspend fun notifySuggestionAccepted(subtype: Subtype, candidate: SuggestionCandidate) {
            if (candidate is ClipboardSuggestionCandidate) {
                lastClipboardItemId = candidate.clipboardItem.id
            }
        }

        override suspend fun notifySuggestionReverted(subtype: Subtype, candidate: SuggestionCandidate) {
            // Do nothing
        }

        override suspend fun removeSuggestion(subtype: Subtype, candidate: SuggestionCandidate): Boolean {
            if (candidate is ClipboardSuggestionCandidate) {
                lastClipboardItemId = candidate.clipboardItem.id
                return true
            }
            return false
        }

        override suspend fun getListOfWords(subtype: Subtype): List<String> {
            return emptyList()
        }

        override suspend fun getFrequencyForWord(subtype: Subtype, word: String): Double {
            return 0.0
        }

        override suspend fun destroy() {
            // Do nothing
        }

        private fun validateClipboardItem(currentItem: ClipboardItem?, lastItemId: Long, contentText: String) =
            currentItem?.takeIf {
                // Check if already used
                it.id != lastItemId
                    // Check if content is empty
                    && contentText.isBlank()
                    // Check if clipboard content has any valid characters
                    && !currentItem.text.isNullOrBlank()
                    && !blankStrRegex.matches(currentItem.text)
            }
    }
}
