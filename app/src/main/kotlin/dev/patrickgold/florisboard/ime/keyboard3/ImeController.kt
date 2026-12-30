/*
 * Copyright (C) 2026 The FlorisBoard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
import dev.patrickgold.florisboard.ime.text.key.KeyCode
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.patrickgold.florisboard.ime.keyboard3

import android.icu.text.BreakIterator
import android.os.SystemClock
import android.text.TextUtils
import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import androidx.compose.runtime.staticCompositionLocalOf
import de.teamknowledge.myboard.ime.BackspaceContextHelper
import de.teamknowledge.myboard.ime.BackspaceReconciler
import de.teamknowledge.myboard.ime.ExpectedSelectionTracker
import de.teamknowledge.myboard.ime.PendingBackspaceEdit
import de.teamknowledge.myboard.ime.PunctuationSpacing
import de.teamknowledge.myboard.nlp.AutoCommitRevertTracker
import de.teamknowledge.myboard.nlp.MyboardPrivacyGate
import de.teamknowledge.myboard.nlp.MyboardSuggestionBridge
import de.teamknowledge.myboard.nlp.MyboardTextContext
import de.teamknowledge.myboard.nlp.SpatialKeyGeometry
import de.teamknowledge.myboard.voice.MyboardVoiceBridge
import dev.patrickgold.florisboard.FlorisImeService
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.ime.ImeUiMode
import dev.patrickgold.florisboard.ime.clipboard.ClipboardManager
import dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardItem
import dev.patrickgold.florisboard.ime.clipboard.provider.ItemType
import dev.patrickgold.florisboard.ime.editor.FlorisEditorInfo
import dev.patrickgold.florisboard.ime.editor.ImeOptions
import dev.patrickgold.florisboard.ime.editor.InputAttributes
import dev.patrickgold.florisboard.ime.io.StorageController
import dev.patrickgold.florisboard.ime.keyboard.IncognitoMode
import dev.patrickgold.florisboard.ime.keyboard3.extension.loadFoundationKeyboard
import dev.patrickgold.florisboard.ime.keyboard3.hint.FlickKeyHintPlacement
import dev.patrickgold.florisboard.ime.keyboard3.hint.LongPressKeyHintPlacement
import dev.patrickgold.florisboard.ime.keyboard3.touch.FnKeyArrangement
import dev.patrickgold.florisboard.ime.keyboard3.touch.InputShiftState
import dev.patrickgold.florisboard.ime.keyboard3.touch.ShiftKeyBehavior
import dev.patrickgold.florisboard.ime.keyboard3.touch.TouchModelCache
import dev.patrickgold.florisboard.ime.keyboard3.touch.TouchModelOptions
import dev.patrickgold.florisboard.ime.media.emoji.EmojiSuggestionType
import dev.patrickgold.florisboard.ime.nlp.BreakIterators
import dev.patrickgold.florisboard.ime.nlp.ClipboardSuggestionCandidate
import dev.patrickgold.florisboard.ime.nlp.SuggestionCandidate
import dev.patrickgold.florisboard.ime.text.key.KeyVariation
import dev.patrickgold.florisboard.lib.FlorisLocale
import dev.patrickgold.florisboard.lib.devtools.flogDebug
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.florisboard.lib.kotlin.collectIn
import org.k3lp.lib.text.K3Descriptor
import org.k3lp.lib.text.K3String
import org.k3lp.lib.text.K3StringOrDescriptor
import org.k3lp.lib.text.asK3String
import org.k3lp.model.K3Model
import org.k3lp.model.layer.K3LayerId
import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3InputMethod
import org.k3lp.runtime.K3SurroundingText
import org.k3lp.runtime.K3TextRange
import java.lang.ref.WeakReference
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Provides the [ImeController] instance this composition tree is associated with.
 */
val LocalImeController = staticCompositionLocalOf<ImeController> {
    error("No IME controller is associated with this composition tree.")
}

@OptIn(ExperimentalAtomicApi::class)
class ImeController(
    storageController: StorageController,
    val clipboardManager: ClipboardManager, // TODO ClipboardController
    initialState: ImeState = ImeState(),
    val touchModelCache: TouchModelCache = TouchModelCache(),
) : K3InputMethod<ImeState, ImeEditor, ImeController.UpdateImeStateScope>(
    initialState = initialState,
) {
    private val prefs by FlorisPreferenceStore
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val breakIterators = BreakIterators()
    // MYBOARD-TEMP: Track pending vs confirmed selections cleanly and reconcile editor-intercepted
    // backspaces (e.g. Firefox/Chrome URL bar inline autocomplete).
    private val expectedSelectionTracker = ExpectedSelectionTracker()
    private var pendingBackspaceEdit: PendingBackspaceEdit? = null
    private var pendingBackspaceSyncJob: Job? = null
    private var backspaceSyncGeneration: Long = 0L
    private var emitInterceptor = AtomicReference<EmitInterceptor?>(null)
    // MYBOARD-TEMP: Bridge to NlpManager/Myboard suggestion & auto-commit hooks.
    var myboardSuggestionBridge: MyboardSuggestionBridge? = null
    // MYBOARD-TEMP: Bridge to Myboard on-device voice dictation hooks.
    var myboardVoiceBridge: MyboardVoiceBridge? = null

    // MYBOARD-TEMP: Commits finalized on-device ASR utterance text at the current cursor position.
    fun commitVoiceText(text: String): Boolean {
        if (text.isEmpty()) return false
        var committed = false
        updateStateBlocking {
            val plan = MyboardTextContext.planReplaceBeforeCursor(
                content = state.content,
                charsToDelete = 0,
                textToInsert = text,
            ) ?: return@updateStateBlocking
            myboardSuggestionBridge?.clearPendingRevert()
            cancelPendingBackspaceSync()
            state.editor.replaceBeforeCursor(0, plan.textToInsert)
            resetContent(plan.newSelection, plan.newSurroundingText)
            expectedSelectionTracker.push(state.content.selection)
            reevaluateInputShiftState()
            committed = true
        }
        return committed
    }

    // MYBOARD-TEMP: Reverts the most recently committed voice utterance in one step.
    fun undoVoiceText(charsToDelete: Int): Boolean {
        if (charsToDelete <= 0) return false
        var undone = false
        updateStateBlocking {
            val plan = MyboardTextContext.planReplaceBeforeCursor(
                content = state.content,
                charsToDelete = charsToDelete,
                textToInsert = "",
            ) ?: return@updateStateBlocking
            cancelPendingBackspaceSync()
            state.editor.replaceBeforeCursor(plan.charsToDeleteBeforeCursor, "")
            resetContent(plan.newSelection, plan.newSurroundingText)
            expectedSelectionTracker.push(state.content.selection)
            reevaluateInputShiftState()
            undone = true
        }
        return undone
    }

    val activeTouchModelOptions = combine<Any, TouchModelOptions>(
        prefs.keyboard.numberRow.asFlow(),
        prefs.keyboard.fnKeyEnabled.asFlow(),
        prefs.keyboard.fnKeyArrangement.asFlow(),
        prefs.keyboard.longPressKeyHintEnabled.asFlow(),
        prefs.keyboard.longPressKeyHintPlacement.asFlow(),
        prefs.keyboard.multiTapHighlightEnabled.asFlow(),
        prefs.keyboard.flickKeyHintEnabled.asFlow(),
        prefs.keyboard.flickKeyHintPlacement.asFlow(),
    ) { values ->
        TouchModelOptions(
            showNumberRow = values[0] as Boolean,
            fnKeyEnabled = values[1] as Boolean,
            fnKeyArrangement = values[2] as FnKeyArrangement,
            longPressKeyHintEnabled = values[3] as Boolean,
            longPressKeyHintPlacement = values[4] as LongPressKeyHintPlacement,
            multiTapHighlightEnabled = values[5] as Boolean,
            flickKeyHintEnabled = values[6] as Boolean,
            flickKeyHintPlacement = values[7] as FlickKeyHintPlacement,
        )
    }.stateIn(scope, SharingStarted.Eagerly, TouchModelOptions.Default)

    // TODO check if we can implement this differently
    val activeSmartbarVisibleDynamicActionsCount = MutableStateFlow(0)

    init {
        combine(
            prefs.devtools.enabled.asFlow(),
            prefs.devtools.showDragAndDropHelpers.asFlow(),
        ) { devtoolsEnabled, showDragAndDropHelpers ->
            devtoolsEnabled && showDragAndDropHelpers
        }.collectIn(scope) { showDragAndDropHelpers ->
            updateState {
                state = state.copy(
                    flags = state.flags
                        .withDebugShowDragAndDropHelpers(showDragAndDropHelpers),
                )
            }
        }

        // TODO proper stateful compilation
        scope.launch {
            loadFoundationKeyboard(this@ImeController, storageController.activeStorage.value)
        }
    }

    fun onHardwareKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (event == null) {
            return false
        }
        return when (keyCode) {
            // TODO KeyEvent.KEYCODE_SPACE (auto-commit candidate)
            KeyEvent.KEYCODE_DEL -> true
            KeyEvent.KEYCODE_FORWARD_DEL -> true
            // TODO KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT
            else -> false
        }
    }

    fun onHardwareKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (event == null) {
            return false
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_DEL -> {
                updateStateBlocking {
                    emitBackspace()
                }
                true
            }
            KeyEvent.KEYCODE_FORWARD_DEL -> {
                updateStateBlocking {
                    emitForwardDelete()
                }
                true
            }
            // TODO KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT
            else -> false
        }
    }

    fun setEmitInterceptor(interceptor: EmitInterceptor?) {
        emitInterceptor.store(interceptor)
    }

    fun snapshotState(): ImeState = activeState.value

    /** Records a single key tap's normalized coordinates into Myboard's RAM-only spatial trace. */
    fun recordSpatialKeyTap(char: Char, normX: Float, normY: Float, geometry: SpatialKeyGeometry?) {
        val snap = activeState.value
        val isPriv = MyboardPrivacyGate.isPrivateOrSensitive(snap)
        myboardSuggestionBridge?.onSpatialKeyTap(char, normX, normY, geometry, isPrivate = isPriv)
    }

    /** Clears Myboard's RAM-only spatial tap trace (e.g. on cursor jump or non-letter action). */
    fun clearSpatialTrace() {
        myboardSuggestionBridge?.clearSpatialTrace()
    }

    // TODO evaluate if we can move to a clean coroutine-based approach in FlorisBoard
    //  for now this helper can be used to update the state from non-suspending contexts
    inline fun updateStateBlocking(crossinline function: UpdateImeStateScope.() -> Unit) {
        runBlocking {
            updateState(function)
        }
    }

    override fun updateStateScopeOf(state: ImeState): UpdateImeStateScope {
        return UpdateImeStateScope(state)
    }

    inner class UpdateImeStateScope(
        state: ImeState,
    ) : UpdateStateScope<ImeState, ImeEditor>(state) {
        private val isPrivateSession: Boolean
            get() = MyboardPrivacyGate.isPrivateOrSensitive(state)

        // MYBOARD-TEMP: Invalidate any pending deferred backspace reconciliation.
        internal fun cancelPendingBackspaceSync() {
            backspaceSyncGeneration++
            pendingBackspaceEdit = null
            pendingBackspaceSyncJob?.cancel()
            pendingBackspaceSyncJob = null
        }

        // MYBOARD-TEMP: Reconcile state.content against live InputConnection when an editor
        // intercepts deleteSurroundingText (e.g. Firefox/Chrome URL bar inline autocomplete).
        private fun reconcileWithEditor(preBackspaceContent: K3Content?): Boolean {
            if (state.editor === ImeEditor.Disconnected || state.editor.info.isRawInputEditor) {
                return false
            }
            val refreshBefore = if (isPrivateSession) 50 else MyboardTextContext.CONTEXT_CHARS_BEFORE
            val refreshAfter = if (isPrivateSession) 10 else MyboardTextContext.CONTEXT_CHARS_AFTER
            val snapshot = state.editor.getSurroundingTextSnapshot(refreshBefore, refreshAfter)
                ?: return false
            val reconciled = BackspaceReconciler.reconcile(
                currentContent = state.content,
                preBackspaceContent = preBackspaceContent,
                snapshot = snapshot,
            )
            if (reconciled != null) {
                resetContent(reconciled.selection, reconciled.surroundingText)
                expectedSelectionTracker.confirm(reconciled.selection)
                return true
            }
            expectedSelectionTracker.confirm(state.content.selection)
            return false
        }

        // MYBOARD-TEMP: Schedule deferred verification of an unconfirmed optimistic backspace.
        private fun schedulePendingBackspaceSync(preContent: K3Content) {
            val gen = ++backspaceSyncGeneration
            pendingBackspaceEdit = PendingBackspaceEdit(
                generation = gen,
                preContent = preContent,
                timestampMs = SystemClock.uptimeMillis(),
            )
            pendingBackspaceSyncJob?.cancel()
            pendingBackspaceSyncJob = scope.launch {
                delay(BackspaceReconciler.DEFERRED_RECONCILE_DELAY_MS)
                updateState {
                    val active = pendingBackspaceEdit
                    if (active == null || active.generation != gen) return@updateState
                    if (!expectedSelectionTracker.hasPendingEdits()) {
                        pendingBackspaceEdit = null
                        pendingBackspaceSyncJob = null
                        return@updateState
                    }
                    pendingBackspaceEdit = null
                    pendingBackspaceSyncJob = null
                    if (reconcileWithEditor(active.preContent)) {
                        myboardSuggestionBridge?.onContentChanged(state.content, isPrivateSession)
                    }
                }
            }
        }

        fun handleStartInputView(
            ic: WeakReference<InputConnection>,
            info: FlorisEditorInfo,
        ) {
            val newTouchLayerId: K3LayerId
            val keyVariation: KeyVariation
            when (info.inputAttributes.type) {
                InputAttributes.Type.NUMBER -> {
                    keyVariation = KeyVariation.NORMAL
                    newTouchLayerId = ImeLayerIds.Numpad
                }
                InputAttributes.Type.PHONE -> {
                    keyVariation = KeyVariation.NORMAL
                    newTouchLayerId = ImeLayerIds.Telpad
                }
                InputAttributes.Type.TEXT -> {
                    keyVariation = when (info.inputAttributes.variation) {
                        InputAttributes.Variation.EMAIL_ADDRESS,
                        InputAttributes.Variation.WEB_EMAIL_ADDRESS,
                            -> {
                            KeyVariation.EMAIL_ADDRESS
                        }
                        InputAttributes.Variation.PASSWORD,
                        InputAttributes.Variation.VISIBLE_PASSWORD,
                        InputAttributes.Variation.WEB_PASSWORD,
                            -> {
                            KeyVariation.PASSWORD
                        }
                        InputAttributes.Variation.URI -> {
                            KeyVariation.URI
                        }
                        else -> {
                            KeyVariation.NORMAL
                        }
                    }
                    newTouchLayerId = ImeLayerIds.Base
                }
                else -> {
                    keyVariation = KeyVariation.NORMAL
                    newTouchLayerId = ImeLayerIds.Base
                }
            }
            val isIncognitoMode = when (prefs.suggestion.incognitoMode.get()) {
                IncognitoMode.FORCE_OFF -> false
                IncognitoMode.FORCE_ON -> true
                IncognitoMode.DYNAMIC_ON_OFF -> {
                    info.imeOptions.flagNoPersonalizedLearning ||
                        prefs.suggestion.forceIncognitoModeFromDynamic.get()
                }
            }
            // MYBOARD-TEMP: Fetch up to 384 chars preceding context when non-private for transformer KV sync.
            val isPrivateStart = MyboardPrivacyGate.isPrivateOrSensitive(
                isIncognitoMode = isIncognitoMode,
                keyVariation = keyVariation,
                inputVariation = info.inputAttributes.variation,
                flagNoPersonalizedLearning = info.imeOptions.flagNoPersonalizedLearning,
            )
            val initialBeforeChars = if (isPrivateStart) 20 else MyboardTextContext.CONTEXT_CHARS_BEFORE
            val initialAfterChars = if (isPrivateStart) 20 else MyboardTextContext.CONTEXT_CHARS_AFTER
            val initialSelection = info.initialSelection
            val initialSurrounding = K3SurroundingText(
                textBefore = info.getInitialTextBeforeCursor(initialBeforeChars)?.toString() ?: "",
                textSelected = info.getInitialSelectedText()?.toString() ?: "",
                textAfter = info.getInitialTextAfterCursor(initialAfterChars)?.toString() ?: "",
            )

            val rememberCapsLockState = prefs.typing.rememberCapsLockState.get() &&
                state.flags.inputShiftState == InputShiftState.CAPS_LOCK

            state = state.copy(
                editor = ImeEditor(ic, info),
                touchLayerId = when {
                    rememberCapsLockState && newTouchLayerId.isTextLayer() -> ImeLayerIds.Caps
                    else -> newTouchLayerId
                },
                flags = state.flags
                    .withKeyVariation(keyVariation)
                    .withImeUiMode(
                        if (state.flags.imeUiMode != ImeUiMode.CLIPBOARD || prefs.clipboard.historyHideOnNextTextField.get()) {
                            ImeUiMode.TEXT
                        } else {
                            state.flags.imeUiMode
                        }
                    )
                    .withActionsOverflowVisible(false)
                    .withActionsEditorVisible(false)
                    .withInputShiftState(
                        when {
                            rememberCapsLockState -> InputShiftState.CAPS_LOCK
                            else -> InputShiftState.UNSHIFTED
                        }
                    )
                    .withComposingEnabled(
                        when (newTouchLayerId) {
                            ImeLayerIds.Numpad, ImeLayerIds.Telpad -> false
                            else -> keyVariation != KeyVariation.PASSWORD &&
                                // TODO review if this is the correct approach for composing region support detection
                                //  important: for codemirror6 in browsers, it is important that composing is disabled,
                                //  else all sorts of weird behavior starts to occur
                                info.isRichInputEditor &&
                                info.inputAttributes.flagTextAutoCorrect
                        }
                    )
                    .withIncognitoMode(isIncognitoMode)
            )
            // MYBOARD-TEMP: Sanitize initial selection vs surrounding text so selection.min >= textBefore.length.
            val initialState = BackspaceReconciler.sanitizeEditorState(
                selection = initialSelection,
                surroundingText = initialSurrounding,
                requestedBeforeChars = initialBeforeChars,
            )
            resetContent(initialState.selection, initialState.surroundingText)
            cancelPendingBackspaceSync()
            expectedSelectionTracker.clear()
            // MYBOARD-TEMP: Reset auto-commit state and trigger initial suggestions (or flush on private field).
            myboardSuggestionBridge?.resetAutoCommitSession()
            if (MyboardPrivacyGate.isPasswordField(keyVariation, info.inputAttributes.variation)) {
                myboardVoiceBridge?.onPasswordFieldEntered()
            }
            if (isPrivateStart) {
                myboardSuggestionBridge?.onPrivateSessionEntered()
            } else {
                myboardSuggestionBridge?.onContentChanged(state.content, isPrivate = false)
            }
        }

        fun handleUpdateSelection(newSelection: K3TextRange) {
            // MYBOARD-TEMP: Ignore CursorAnchorInfo updates with no selection (-1, -1).
            if (!BackspaceReconciler.isValidSelection(newSelection)) {
                return
            }
            if (expectedSelectionTracker.consumeIfExpected(newSelection)) {
                if (!expectedSelectionTracker.hasPendingEdits()) {
                    cancelPendingBackspaceSync()
                }
                flogDebug { "DEDUPLICATED!!1" }
                return
            }
            cancelPendingBackspaceSync()
            // MYBOARD-TEMP: Fetch up to 384 chars preceding and 64 chars following context atomically
            // (API 31+) so a stale async selection is never paired with newer surrounding text.
            val beforeChars = if (isPrivateSession) 50 else MyboardTextContext.CONTEXT_CHARS_BEFORE
            val afterChars = if (isPrivateSession) 10 else MyboardTextContext.CONTEXT_CHARS_AFTER
            val snapshot = state.editor.getSurroundingTextSnapshot(beforeChars, afterChars)
            val resolved = BackspaceReconciler.resolveSelectionUpdate(newSelection, snapshot)
            resetContent(resolved.selection, resolved.surroundingText)
            expectedSelectionTracker.confirm(resolved.selection)
            myboardSuggestionBridge?.clearPendingRevert()
            myboardSuggestionBridge?.onContentChanged(state.content, isPrivateSession)
        }

        override fun emit(value: K3StringOrDescriptor) {
            val interceptor = emitInterceptor.load()
            if (interceptor != null) {
                interceptor.onEmit(value)
                return
            }
            super.emit(value)
        }

        // MYBOARD-TEMP: Shared word-boundary auto-commit executor (Space, punctuation, newline, Enter action).
        private fun tryMyboardAutoCommit(trailingSeparator: String): Boolean {
            if (state.editor.info.isRawInputEditor || isPrivateSession) return false
            val decision = myboardSuggestionBridge?.evaluateAutoCommit(state.content, isPrivate = false)
                ?: return false
            val plan = MyboardTextContext.planReplaceBeforeCursor(
                content = state.content,
                charsToDelete = decision.originalWord.length,
                textToInsert = decision.committedWord + trailingSeparator,
            ) ?: return false
            cancelPendingBackspaceSync()
            state.editor.replaceBeforeCursor(plan.charsToDeleteBeforeCursor, plan.textToInsert)
            resetContent(plan.newSelection, plan.newSurroundingText)
            expectedSelectionTracker.push(state.content.selection)
            myboardSuggestionBridge?.recordAutoCommit(
                originalWord = decision.originalWord,
                committedWord = decision.committedWord,
                trailingSeparator = trailingSeparator,
                endCursorOffset = plan.newSelection.min,
                candidate = decision.candidate,
            )
            myboardSuggestionBridge?.notifyCandidateAccepted(decision.candidate, isPrivate = isPrivateSession)
            myboardSuggestionBridge?.clearSpatialTrace()
            myboardSuggestionBridge?.onContentChanged(state.content, isPrivate = false)
            return true
        }

        override fun emitText(value: K3String) = emitText(value, isTyped = true)

        private fun emitText(value: K3String, isTyped: Boolean) {
            // MYBOARD-TEMP: Word-boundary auto-commit hook (Space, punctuation, newline) with 1-step revert tracking.
            val rawText = value.toText()
            if (AutoCommitRevertTracker.isAutoCommitTrigger(rawText, state.flags.keyVariation)) {
                if (tryMyboardAutoCommit(trailingSeparator = rawText)) {
                    return
                }
                if (!state.editor.info.isRawInputEditor && !isPrivateSession) {
                    myboardSuggestionBridge?.onWordCommitted(state.content, isPrivate = false)
                }
                myboardSuggestionBridge?.clearSpatialTrace()
            }
            myboardSuggestionBridge?.clearPendingRevert()
            cancelPendingBackspaceSync()
            // MYBOARD-TEMP: Attach typed punctuation to the preceding word across ordinary spaces.
            val spacingEdit = if (isTyped) {
                PunctuationSpacing.plan(state.content, rawText, state.editor.info.inputAttributes, isPrivateSession) {
                    state.editor.getSurroundingTextSnapshot(it, 0)
                }
            } else null
            if (spacingEdit != null) {
                state.editor.replaceBeforeCursor(spacingEdit.charsToDeleteBeforeCursor, spacingEdit.textToInsert)
                super.resetContent(spacingEdit.newSelection, spacingEdit.newSurroundingText)
            } else {
                // MYBOARD-TEMP: Pass pre-edit content to ImeEditor for minimal InputConnection diffs.
                state.editor.withPreviousContent(state.content) {
                    super.emitText(value)
                }
            }
            expectedSelectionTracker.push(state.content.selection)
            reevaluateInputShiftState()
            // MYBOARD-TEMP: Trigger hybrid suggestions after text emission.
            myboardSuggestionBridge?.onContentChanged(state.content, isPrivateSession)
        }

        override fun emitDescriptor(descriptor: K3Descriptor) {
            val windowController = FlorisImeService.windowControllerOrNull()
            when (descriptor) {
                // TODO once k3lp supports this remove
                ImeActions.Delete -> emitForwardDelete()
                // TODO evaluate use of modern cursor anchor API instead of sending raw key events
                ImeActions.ArrowDown -> state.editor.sendDownUpKeyEvent(KeyEvent.KEYCODE_DPAD_DOWN)
                ImeActions.ArrowLeft -> state.editor.sendDownUpKeyEvent(KeyEvent.KEYCODE_DPAD_LEFT)
                ImeActions.ArrowRight -> state.editor.sendDownUpKeyEvent(KeyEvent.KEYCODE_DPAD_RIGHT)
                ImeActions.ArrowUp -> state.editor.sendDownUpKeyEvent(KeyEvent.KEYCODE_DPAD_UP)
                // TODO clipboard manager needs a rewrite to match the new state paradigm
                ImeActions.ClipboardCopy -> {
                    if (state.editor.info.isRichInputEditor) {
                        val text = state.content.surroundingText.textSelected
                        if (text.isNotEmpty()) {
                            clipboardManager.addNewPlaintext(text)
                        }
                    } else {
                        state.editor.performClipboardCopy()
                    }
                }
                ImeActions.ClipboardCut -> {
                    if (state.editor.info.isRichInputEditor) {
                        val text = state.content.surroundingText.textSelected
                        if (text.isNotEmpty()) {
                            clipboardManager.addNewPlaintext(text)
                            emitBackspace()
                        }
                    } else {
                        state.editor.performClipboardCut()
                    }
                }
                ImeActions.ClipboardPaste -> {
                    if (state.editor.info.isRichInputEditor) {
                        emitClipboardItem(clipboardManager.primaryClip)
                    } else {
                        state.editor.performClipboardPaste()
                    }
                }
                ImeActions.ClipboardClearHistory -> clipboardManager.clearHistory()
                ImeActions.ClipboardClearFullHistory -> clipboardManager.clearFullHistory()
                ImeActions.ClipboardClearPrimaryClip -> {
                    if (prefs.clipboard.clearPrimaryClipAffectsHistoryIfUnpinned.get()) {
                        clipboardManager.primaryClip?.let { clipboardManager.deleteClip(it, onlyIfUnpinned = true) }
                    }
                    clipboardManager.updatePrimaryClip(null)
                    // TODO we have no ref here:
                    //  appContext.showShortToastSync(R.string.clipboard__cleared_primary_clip)
                }
                ImeActions.SelectAll -> state.editor.performSelectAll()
                ImeActions.Share -> {
                    val text = state.content.surroundingText.textSelected
                    if (text.isNotEmpty()) {
                        state.editor.performTextShare()
                    }
                }
                ImeActions.ShowImeWindow -> FlorisImeService.showUi()
                ImeActions.HideImeWindow -> FlorisImeService.hideUi()
                ImeActions.ShowTextPanel -> {
                    state = state.copy(
                        flags = state.flags.withImeUiMode(ImeUiMode.TEXT),
                    )
                }
                ImeActions.ShowMediaPanel -> {
                    state = state.copy(
                        flags = state.flags.withImeUiMode(ImeUiMode.MEDIA),
                    )
                }
                ImeActions.ShowClipboardPanel -> {
                    state = state.copy(
                        flags = state.flags.withImeUiMode(ImeUiMode.CLIPBOARD),
                    )
                }
                ImeActions.Undo -> state.editor.performUndo()
                ImeActions.Redo -> state.editor.performRedo()
                ImeActions.Settings -> FlorisImeService.launchSettings()
                ImeActions.ShowInputMethodPicker -> FlorisImeService.showImePicker()
                ImeActions.SwitchToPrevInputMethod -> FlorisImeService.switchToPrevInputMethod()
                ImeActions.SwitchToNextInputMethod -> FlorisImeService.switchToNextInputMethod()
                ImeActions.ShowSubtypePicker -> {} // TODO
                ImeActions.SwitchToPrevSubtype -> {} // TODO
                ImeActions.SwitchToNextSubtype -> {} // TODO
                ImeActions.ToggleActionsEditor -> {
                    state = state.copy(
                        flags = state.flags
                            .withActionsEditorVisible(!state.flags.isActionsEditorVisible),
                    )
                }
                ImeActions.ToggleActionsOverflow -> {
                    state = state.copy(
                        flags = state.flags
                            .withActionsOverflowVisible(!state.flags.isActionsOverflowVisible),
                    )
                }
                ImeActions.ToggleCompactLayout -> windowController?.actions?.toggleCompactLayout()
                ImeActions.ToggleFloatingWindow -> windowController?.actions?.toggleFloatingWindow()
                ImeActions.ToggleResizeMode -> windowController?.editor?.toggleEnabled()
                ImeActions.CompactLayoutToLeft -> windowController?.actions?.compactLayoutToLeft()
                ImeActions.CompactLayoutToRight -> windowController?.actions?.compactLayoutToRight()
                ImeActions.ExternalVoiceInput -> {
                    // MYBOARD-TEMP: Route Smartbar mic tap to on-device sherpa-onnx ASR when enabled.
                    val handled = myboardVoiceBridge?.toggleVoiceDictation(
                        isPasswordField = MyboardPrivacyGate.isPasswordField(
                            state.flags.keyVariation,
                            state.editor.info.inputAttributes.variation,
                        ),
                        isIncognitoMode = state.flags.isIncognitoMode,
                    ) == true
                    if (!handled) {
                        FlorisImeService.switchToVoiceInputMethod()
                    }
                }
                else -> super.emitDescriptor(descriptor)
            }
            reevaluateInputShiftState()
        }

        override fun emitBackspace() {
            // MYBOARD-TEMP: 1-step immediate backspace revert for space auto-commit.
            if (!state.editor.info.isRawInputEditor) {
                val revert = myboardSuggestionBridge?.consumeBackspaceRevert(state.content)
                if (revert != null) {
                    val plan = MyboardTextContext.planReplaceBeforeCursor(
                        content = state.content,
                        charsToDelete = revert.charsToDelete,
                        textToInsert = revert.restoreText,
                    )
                    if (plan != null) {
                        cancelPendingBackspaceSync()
                        state.editor.replaceBeforeCursor(plan.charsToDeleteBeforeCursor, plan.textToInsert)
                        resetContent(plan.newSelection, plan.newSurroundingText)
                        expectedSelectionTracker.push(state.content.selection)
                        revert.revertedCandidate?.let {
                            myboardSuggestionBridge?.notifyCandidateReverted(
                                candidate = it,
                                originalWord = revert.restoreText,
                                isPrivate = isPrivateSession,
                            )
                        }
                        myboardSuggestionBridge?.clearSpatialTrace()
                        myboardSuggestionBridge?.onContentChanged(state.content, isPrivateSession)
                        return
                    }
                }
            }
            myboardSuggestionBridge?.onSpatialBackspace()
            // MYBOARD-TEMP: Reconcile before backspace when k3lp thinks textBefore is empty or a
            // previous backspace was not confirmed by the editor (e.g. Firefox URL bar autocomplete).
            val previousPending = pendingBackspaceEdit
            if (!state.editor.info.isRawInputEditor &&
                BackspaceReconciler.shouldReconcileBeforeBackspace(
                    currentContent = state.content,
                    pendingBackspace = previousPending,
                    hasPendingEdits = expectedSelectionTracker.hasPendingEdits(),
                    nowMs = SystemClock.uptimeMillis(),
                )
            ) {
                reconcileWithEditor(previousPending?.preContent)
            }
            cancelPendingBackspaceSync()
            // MYBOARD-TEMP: Refresh surrounding text if running low while offset > 0 so backspace
            // never stalls after exhausting the initial 20/50-char textBefore buffer.
            if (BackspaceContextHelper.needsContextRefresh(state.content)) {
                val refreshBefore = if (isPrivateSession) 50 else MyboardTextContext.CONTEXT_CHARS_BEFORE
                val refreshAfter = if (isPrivateSession) 10 else MyboardTextContext.CONTEXT_CHARS_AFTER
                val snapshot = state.editor.getSurroundingTextSnapshot(refreshBefore, refreshAfter)
                if (snapshot != null) {
                    val resolved = BackspaceReconciler.resolveSelectionUpdate(
                        reportedSelection = state.content.selection,
                        snapshot = snapshot,
                    )
                    if (resolved.selection != state.content.selection ||
                        resolved.surroundingText.textBefore.length > state.content.surroundingText.textBefore.length
                    ) {
                        resetContent(resolved.selection, resolved.surroundingText)
                        expectedSelectionTracker.confirm(resolved.selection)
                    }
                }
            }
            if (state.content.selection.isCollapsed() &&
                state.content.surroundingText.textBefore.isEmpty() &&
                (state.content.selection.min > 0 || state.editor.info.isRawInputEditor)
            ) {
                state.editor.deleteSurroundingText(charsBefore = 1, charsAfter = 0)
                myboardSuggestionBridge?.onContentChanged(state.content, isPrivateSession)
                return
            }
            val preContent = state.content
            // MYBOARD-TEMP: Pass pre-edit content to ImeEditor for minimal InputConnection diffs.
            state.editor.withPreviousContent(preContent) {
                super.emitBackspace()
            }
            if (state.content != preContent) {
                expectedSelectionTracker.push(state.content.selection)
                if (!state.editor.info.isRawInputEditor) {
                    schedulePendingBackspaceSync(preContent)
                }
            }
            // MYBOARD-TEMP: Trigger hybrid suggestions after backspace.
            myboardSuggestionBridge?.onContentChanged(state.content, isPrivateSession)
        }

        override fun emitEnter() {
            val info = state.editor.info
            val isShiftPressed = false // TODO inputEventDispatcher.isPressed(KeyCode.SHIFT)
            if (info.imeOptions.flagNoEnterAction || info.inputAttributes.flagTextMultiLine && isShiftPressed) {
                emitEnterKey()
            } else {
                when (val action = info.imeOptions.action) {
                    ImeOptions.Action.UNSPECIFIED,
                    ImeOptions.Action.DONE,
                    ImeOptions.Action.GO,
                    ImeOptions.Action.NEXT,
                    ImeOptions.Action.PREVIOUS,
                    ImeOptions.Action.SEARCH,
                    ImeOptions.Action.SEND -> emitEnterAction(action)
                    else -> emitEnterKey()
                }
            }
        }

        fun emitEnterKey() {
            val info = state.editor.info
            if (info.isRawInputEditor) {
                state.editor.sendDownUpKeyEvent(KeyEvent.KEYCODE_ENTER)
            } else {
                emitText(NEWLINE_SEQ)
            }
        }

        fun emitEnterAction(action: ImeOptions.Action) {
            // MYBOARD-TEMP: Apply pending word auto-commit before Enter editor action (e.g., Send/Done).
            if (AutoCommitRevertTracker.isAutoCommitTriggerOnEnterAction(state.flags.keyVariation)) {
                tryMyboardAutoCommit(trailingSeparator = "")
            }
            state.editor.performEditorAction(action)
        }

        fun emitForwardDelete() {
            cancelPendingBackspaceSync()
            // TODO request additional text if too low on context length
            if (state.content.selection.isNotCollapsed()) {
                emitBackspace()
            } else {
                val newSurroundingText = state.content.surroundingText.copy(
                    textAfter = state.content.surroundingText.textAfter.let { text ->
                        // TODO unicode
                        if (text.isEmpty()) text else text.substring(1)
                    },
                )
                state = state.copy(
                    content = state.content.copy(
                        surroundingText = newSurroundingText,
                    ),
                )
                state.editor.deleteSurroundingText(
                    charsBefore = 0,
                    charsAfter = 1, // TODO
                )
            }
        }

        fun emitCandidate(candidate: SuggestionCandidate) {
//            scope.launch {
//                candidate.sourceProvider?.notifySuggestionAccepted(subtypeManager.activeSubtype, candidate)
//            }
            when (candidate) {
                is ClipboardSuggestionCandidate -> emitClipboardItem(candidate.clipboardItem)
                else -> emitCompletion(candidate)
            }
        }

        fun emitClipboardItem(item: ClipboardItem?): Boolean {
            return item != null && when (item.type) {
                ItemType.TEXT -> {
                    val text = item.text?.asK3String()
                    if (text != null) {
                        emitText(text, isTyped = false)
                        true
                    } else {
                        false
                    }
                }
                ItemType.IMAGE, ItemType.VIDEO -> {
                    state.editor.performClipboardPasteMedia(item)
                }
            }.also {
                if (prefs.clipboard.historyHideOnPaste.get()) {
                    state = state.copy(
                        flags = state.flags.withImeUiMode(ImeUiMode.TEXT)
                    )
                }
            }
        }

        fun emitCompletion(candidate: SuggestionCandidate): Boolean {
            val text = candidate.text.toString()
            if (text.isEmpty() || state.editor.info.isRawInputEditor) return false
            // MYBOARD-TEMP: Commit candidate completion (replacing active word around cursor or inserting next word).
            val plan = MyboardTextContext.planCompletion(state.content, text) ?: return false
            myboardSuggestionBridge?.clearPendingRevert()
            cancelPendingBackspaceSync()
            state.editor.replaceAroundCursor(
                charsBefore = plan.charsToDeleteBeforeCursor,
                charsAfter = plan.charsToDeleteAfterCursor,
                replacement = plan.textToInsert,
            )
            resetContent(plan.newSelection, plan.newSurroundingText)
            expectedSelectionTracker.push(state.content.selection)
            myboardSuggestionBridge?.notifyCandidateAccepted(candidate, isPrivate = isPrivateSession)
            myboardSuggestionBridge?.clearSpatialTrace()
            myboardSuggestionBridge?.onContentChanged(state.content, isPrivateSession)
            return true
        }

        override fun switchTouchLayer(newTouchLayerId: K3LayerId) {
            if (newTouchLayerId.isTextLayer()) {
                super.switchTouchLayer(state.flags.inputShiftState.correspondingLayerId)
            } else {
                super.switchTouchLayer(newTouchLayerId)
            }
        }

        fun cycleInputShiftState(isDoubleTap: Boolean) {
            val shiftKeyBehavior = prefs.typing.shiftKeyBehavior.get()
            val oldInputShiftState = state.flags.inputShiftState
            val newInputShiftState = when (shiftKeyBehavior) {
                ShiftKeyBehavior.CAPSLOCK_BY_DOUBLE_TAP -> when {
                    isDoubleTap -> InputShiftState.CAPS_LOCK
                    oldInputShiftState == InputShiftState.UNSHIFTED -> InputShiftState.SHIFTED_MANUAL
                    else -> InputShiftState.UNSHIFTED
                }
                ShiftKeyBehavior.CAPSLOCK_BY_CYCLE -> when (oldInputShiftState) {
                    InputShiftState.UNSHIFTED -> InputShiftState.SHIFTED_MANUAL
                    InputShiftState.SHIFTED_MANUAL -> InputShiftState.CAPS_LOCK
                    InputShiftState.SHIFTED_AUTOMATIC -> InputShiftState.UNSHIFTED
                    InputShiftState.CAPS_LOCK -> InputShiftState.UNSHIFTED
                }
            }
            state = state.copy(
                touchLayerId = newInputShiftState.correspondingLayerId,
                flags = state.flags.withInputShiftState(newInputShiftState),
            )
        }

        fun revertCycleInputShiftState(
            newTouchLayerId: K3LayerId,
            newInputShiftState: InputShiftState,
        ) {
            state = state.copy(
                touchLayerId = newTouchLayerId,
                flags = state.flags.withInputShiftState(newInputShiftState),
            )
        }

        // MYBOARD-TEMP: Activate Caps Lock from Shift long-press until upstream implements it in keyboard3
        fun setInputShiftState(newInputShiftState: InputShiftState) {
            state = state.copy(
                touchLayerId = newInputShiftState.correspondingLayerId,
                flags = state.flags.withInputShiftState(newInputShiftState),
            )
        }

        fun reevaluateInputShiftState() {
            val isPeekOngoing = false // TODO
            if (state.flags.inputShiftState == InputShiftState.CAPS_LOCK || isPeekOngoing) return
            val capsMode = state.content.cursorCapsMode(state.editor.info.inputAttributes)
            val shift = prefs.typing.autoCapitalization.get()
                && capsMode != InputAttributes.CapsMode.NONE
                // && subtypeManager.activeSubtype.primaryLocale.supportsCapitalization
            val inputShiftState = when {
                shift -> InputShiftState.SHIFTED_AUTOMATIC
                else -> InputShiftState.UNSHIFTED
            }
            val touchLayerId = when {
                state.touchLayerId.isTextLayer() -> inputShiftState.correspondingLayerId
                else -> state.touchLayerId
            }
            state = state.copy(
                touchLayerId = touchLayerId,
                flags = state.flags.withInputShiftState(inputShiftState),
            )
        }

        override fun resetContent(newSelection: K3TextRange, newSurrounding: K3SurroundingText) {
            super.resetContent(newSelection, newSurrounding)
            reevaluateInputShiftState()
        }

        override fun resetContent() {
            super.resetContent()
            reevaluateInputShiftState()
        }

        fun handleFinishInputView() {
            resetContent()
            state = state.copy(editor = ImeEditor.Disconnected)
            cancelPendingBackspaceSync()
            expectedSelectionTracker.clear()
            // MYBOARD-TEMP: Clear suggestions, auto-commit session, stop active voice, and arm `:ml` idle timer.
            myboardVoiceBridge?.onFinishInputView()
            myboardSuggestionBridge?.resetAutoCommitSession()
            myboardSuggestionBridge?.onFinishInputView()
        }

        override fun evaluateCompositionOf(
            model: K3Model,
            selection: K3TextRange,
            surroundingText: K3SurroundingText
        ): K3TextRange? {
            if (selection.isNotCollapsed() || !state.flags.isComposingEnabled) {
                return null
            }
            // TODO rework how we get the primary locale
            val locale = FlorisLocale.fromTag(model.locales.getOrElse(0) { "" })
            return breakIterators.word(locale) {
                it.setText(surroundingText.textBefore)
                val end = it.last()
                val isWord = it.ruleStatus != BreakIterator.WORD_NONE
                if (isWord) {
                    val start = it.previous().let { pos ->
                        // Include Emoji indicator in local composing. This is required so that emoji suggestion indicator
                        // can be detected in the composing text.
                        (pos - 1).takeIf { updatedPos ->
                            surroundingText.textBefore.getOrNull(updatedPos) == EmojiSuggestionType.LEADING_COLON.prefix.first()
                        } ?: pos
                    }
                    val offset = (selection.min - surroundingText.textBefore.length).coerceAtLeast(0)
                    K3TextRange(start + offset, end + offset)
                } else {
                    null
                }
            }
        }
    }

    companion object {
        private val NEWLINE_SEQ = "\n".asK3String()
    }
}

enum class OperationUnit {
    CHARACTERS,
    WORDS;
}

enum class OperationScope {
    BEFORE_CURSOR,
    AFTER_CURSOR;
}

fun interface EmitInterceptor {
    fun onEmit(value: K3StringOrDescriptor)
}

fun K3Content.cursorCapsMode(inputAttributes: InputAttributes): InputAttributes.CapsMode {
    return InputAttributes.CapsMode.fromFlags(
        TextUtils.getCapsMode(surroundingText.textBefore, surroundingText.textBefore.length, inputAttributes.raw)
    )
}
