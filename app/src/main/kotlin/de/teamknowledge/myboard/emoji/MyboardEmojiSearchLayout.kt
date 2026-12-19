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

package de.teamknowledge.myboard.emoji

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isUnspecified
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.emoji2.text.EmojiCompat
import de.teamknowledge.myboard.nlp.MyboardPrivacyGate
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.ime.keyboard.FlorisImeSizing
import dev.patrickgold.florisboard.ime.keyboard3.ImeActions
import dev.patrickgold.florisboard.ime.keyboard3.ImeLayerIds
import dev.patrickgold.florisboard.ime.keyboard3.LocalImeController
import dev.patrickgold.florisboard.ime.keyboard3.interaction.InteractionKind
import dev.patrickgold.florisboard.ime.keyboard3.interaction.LocalInteractionController
import dev.patrickgold.florisboard.ime.keyboard3.touch.InputShiftState
import dev.patrickgold.florisboard.ime.keyboard3.ui.ImeKeyboardBox
import dev.patrickgold.florisboard.ime.media.emoji.Emoji
import dev.patrickgold.florisboard.ime.media.emoji.EmojiHistoryHelper
import dev.patrickgold.florisboard.ime.media.emoji.EmojiSet
import dev.patrickgold.florisboard.ime.media.emoji.EmojiSkinTone
import dev.patrickgold.florisboard.ime.media.emoji.EmojiText
import dev.patrickgold.florisboard.ime.media.emoji.FlorisEmojiCompat
import dev.patrickgold.florisboard.ime.theme.FlorisImeUi
import dev.patrickgold.florisboard.subtypeManager
import dev.patrickgold.jetpref.datastore.model.collectAsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.florisboard.lib.android.AndroidKeyguardManager
import org.florisboard.lib.android.systemService
import org.florisboard.lib.compose.stringRes
import org.florisboard.lib.snygg.SnyggSelector
import org.florisboard.lib.snygg.ui.SnyggBox
import org.florisboard.lib.snygg.ui.SnyggColumn
import org.florisboard.lib.snygg.ui.SnyggIcon
import org.florisboard.lib.snygg.ui.SnyggIconButton
import org.florisboard.lib.snygg.ui.SnyggRow
import org.florisboard.lib.snygg.ui.rememberSnyggThemeQuery
import org.k3lp.lib.text.asK3String
import kotlin.math.ceil

private val SearchEmojiCellSize = 44.dp
private val SearchResultsStripHeight = 48.dp
private val SearchBarPillShape = RoundedCornerShape(50)

private data class EmojiSearchBarState(
    val query: EmojiSearchQueryState = EmojiSearchQueryState.Empty,
    val editVersion: Int = 0,
)

private val SearchVariantsTriangleLtr = GenericShape { size, _ ->
    moveTo(x = size.width, y = 0f)
    lineTo(x = size.width, y = size.height)
    lineTo(x = 0f, y = size.height)
}

private val SearchVariantsTriangleRtl = GenericShape { size, _ ->
    moveTo(x = 0f, y = 0f)
    lineTo(x = size.width, y = size.height)
    lineTo(x = 0f, y = size.height)
}

/**
 * Compact pill button shown in `MediaBottomRow` to open Myboard's bilingual Emoji Search.
 */
@Composable
fun MyboardEmojiSearchTriggerButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionController = LocalInteractionController.current
    val surfaceStyle = rememberSnyggThemeQuery(FlorisImeUi.SmartbarSharedActionsToggle.elementName)
    val bg = surfaceStyle.background().takeUnless { it.isUnspecified || it.alpha == 0f }
        ?: Color.Gray.copy(alpha = 0.2f)
    val fg = surfaceStyle.foreground().takeUnless { it.isUnspecified }
        ?: Color.White

    Row(
        modifier = modifier
            .height(34.dp)
            .clip(SearchBarPillShape)
            .background(bg)
            .clickable {
                interactionController.performFeedback(InteractionKind.KeyPress)
                onClick()
            }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = Icons.Default.Search,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = stringRes(R.string.myboard__emoji_search__button),
            color = fg,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Full-featured, strictly offline bilingual (DE + EN) Emoji Search layout rendered inside
 * `MediaInputLayout`.
 *
 * Uses `imeController.setEmitInterceptor(...)` rather than a nested `BasicTextField` so the
 * host app's `InputConnection` and window focus remain completely undisturbed while the full
 * QWERTZ/QWERTY `ImeKeyboardBox` types into the search bar.
 */
@Composable
fun MyboardEmojiSearchLayout(
    onBackToPalette: () -> Unit,
    onExitToText: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val prefs by FlorisPreferenceStore
    val context = LocalContext.current
    val imeController = LocalImeController.current
    val interactionController = LocalInteractionController.current
    val subtypeManager by context.subtypeManager()
    val scope = rememberCoroutineScope()

    val imeState by imeController.activeState.collectAsState()
    val editorInfo by remember { derivedStateOf { imeState.editor.info } }
    val metadataVersion = editorInfo.emojiCompatMetadataVersion
    val replaceAll = editorInfo.emojiCompatReplaceAll
    val emojiCompatInstance by FlorisEmojiCompat.getAsFlow(replaceAll).collectAsState()

    val preferredSkinTone by prefs.emoji.preferredSkinTone.collectAsState()
    val emojiHistoryEnabled by prefs.emoji.historyEnabled.collectAsState()
    val emojiHistory by prefs.emoji.historyData.collectAsState()

    val androidKeyguardManager = remember { context.systemService(AndroidKeyguardManager::class) }
    val deviceLocked = androidKeyguardManager.isDeviceLocked || androidKeyguardManager.isKeyguardLocked

    val systemFontPaint = remember {
        Paint().apply {
            typeface = Typeface.DEFAULT
        }
    }

    val currentOnBackToPalette by rememberUpdatedState(onBackToPalette)
    val currentOnExitToText by rememberUpdatedState(onExitToText)

    // Thread-safe state flow updated atomically from EmitInterceptor (may run on Dispatchers.Default)
    // and observed directly by Compose.
    val barStateFlow = remember { MutableStateFlow(EmojiSearchBarState()) }
    val barState by barStateFlow.collectAsState()
    val queryState = barState.query
    val editVersion = barState.editVersion

    // Load and cache bilingual (DE + EN + active subtype) emoji index off the main thread.
    var searchIndex by remember { mutableStateOf(MyboardEmojiSearchIndex.Empty) }
    var isIndexLoaded by remember { mutableStateOf(false) }

    val activeSubtypeLocales = remember(subtypeManager.activeSubtype) {
        subtypeManager.activeSubtype.locales()
    }

    LaunchedEffect(emojiCompatInstance, metadataVersion, activeSubtypeLocales) {
        val compat = emojiCompatInstance
        val salt = "${compat != null}:$metadataVersion"
        searchIndex = MyboardEmojiSearchIndex.loadBilingual(
            context = context,
            extraLocales = activeSubtypeLocales,
            cacheSalt = salt,
            isEmojiSupported = { value ->
                compat?.getEmojiMatch(value, metadataVersion) == EmojiCompat.EMOJI_SUPPORTED ||
                    systemFontPaint.hasGlyph(value)
            },
        )
        isIndexLoaded = true
    }

    val pinnedValues = remember(emojiHistory, emojiHistoryEnabled, deviceLocked) {
        if (!emojiHistoryEnabled || deviceLocked) emptySet()
        else emojiHistory.pinned.mapTo(HashSet()) { it.value }
    }
    val recentValues = remember(emojiHistory, emojiHistoryEnabled, deviceLocked) {
        if (!emojiHistoryEnabled || deviceLocked) emptySet()
        else emojiHistory.recent.mapTo(HashSet()) { it.value }
    }

    // Fallback row when query is blank: pinned + recent emojis (resolved to full EmojiSet when
    // available so long-press skin tones work), padded with popular smileys.
    val emptyQuerySuggestions = remember(searchIndex, emojiHistory, emojiHistoryEnabled, deviceLocked) {
        val result = ArrayList<EmojiSet>(MyboardEmojiSearchIndex.DEFAULT_POPULAR_LIMIT)
        val seen = HashSet<String>(32)
        if (emojiHistoryEnabled && !deviceLocked) {
            for (emoji in emojiHistory.pinned) {
                if (seen.add(emoji.value)) {
                    result.add(searchIndex.findSetForValue(emoji.value) ?: EmojiSet(listOf(emoji)))
                }
            }
            for (emoji in emojiHistory.recent) {
                if (seen.add(emoji.value)) {
                    result.add(searchIndex.findSetForValue(emoji.value) ?: EmojiSet(listOf(emoji)))
                }
            }
        }
        if (result.size < MyboardEmojiSearchIndex.DEFAULT_POPULAR_LIMIT) {
            for (popular in searchIndex.popularFallback(MyboardEmojiSearchIndex.DEFAULT_POPULAR_LIMIT)) {
                val baseVal = popular.emojis.first().value
                if (seen.add(baseVal)) {
                    result.add(popular)
                }
            }
        }
        result
    }

    var searchResults by remember { mutableStateOf<List<EmojiSet>>(emptyList()) }
    LaunchedEffect(searchIndex, queryState.text, pinnedValues, recentValues) {
        val q = queryState.text
        searchResults = if (q.isBlank()) {
            emptyList()
        } else {
            withContext(Dispatchers.Default) {
                searchIndex.search(
                    rawQuery = q,
                    limit = MyboardEmojiSearchIndex.DEFAULT_MAX_RESULTS,
                    pinnedValues = pinnedValues,
                    recentValues = recentValues,
                )
            }
        }
    }

    val displayedResults = if (queryState.text.isBlank()) emptyQuerySuggestions else searchResults
    val resultsListState = rememberLazyListState()
    LaunchedEffect(queryState.text) {
        if (resultsListState.firstVisibleItemIndex != 0 || resultsListState.firstVisibleItemScrollOffset != 0) {
            resultsListState.scrollToItem(0)
        }
    }

    // Intercept keyboard output while Emoji Search is mounted and cleanly restore on dispose.
    DisposableEffect(imeController) {
        val cleanupScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        cleanupScope.launch {
            imeController.updateState {
                setInputShiftState(InputShiftState.UNSHIFTED)
                if (state.touchLayerId != ImeLayerIds.Base) {
                    switchTouchLayer(ImeLayerIds.Base)
                }
            }
        }
        imeController.setEmitInterceptor { emitted ->
            var outcome: EmojiSearchEmitOutcome = EmojiSearchEmitOutcome.ConsumedNoOp
            barStateFlow.update { current ->
                val reduced = EmojiSearchEmitReducer.reduce(current.query, emitted)
                outcome = reduced
                if (reduced is EmojiSearchEmitOutcome.QueryUpdated) {
                    EmojiSearchBarState(
                        query = reduced.newState,
                        editVersion = current.editVersion + 1,
                    )
                } else {
                    current
                }
            }
            when (val resolved = outcome) {
                is EmojiSearchEmitOutcome.QueryUpdated -> {
                    imeController.clearSpatialTrace()
                    if (resolved.shouldUnshiftAfterChar) {
                        val shiftState = imeController.snapshotState().flags.inputShiftState
                        if (shiftState == InputShiftState.SHIFTED_MANUAL ||
                            shiftState == InputShiftState.SHIFTED_AUTOMATIC
                        ) {
                            cleanupScope.launch {
                                imeController.updateState {
                                    val s = state.flags.inputShiftState
                                    if (s == InputShiftState.SHIFTED_MANUAL || s == InputShiftState.SHIFTED_AUTOMATIC) {
                                        setInputShiftState(InputShiftState.UNSHIFTED)
                                    }
                                }
                            }
                        }
                    }
                }
                EmojiSearchEmitOutcome.ExitToEmojiPicker -> {
                    imeController.setEmitInterceptor(null)
                    cleanupScope.launch(Dispatchers.Main) {
                        currentOnBackToPalette()
                    }
                }
                EmojiSearchEmitOutcome.ExitToTextPanel -> {
                    imeController.setEmitInterceptor(null)
                    cleanupScope.launch(Dispatchers.Main) {
                        currentOnExitToText()
                    }
                }
                is EmojiSearchEmitOutcome.ExitAndForwardDescriptor -> {
                    imeController.setEmitInterceptor(null)
                    cleanupScope.launch(Dispatchers.Main) {
                        currentOnBackToPalette()
                    }
                    cleanupScope.launch {
                        imeController.updateState {
                            emitDescriptor(resolved.descriptor)
                        }
                    }
                }
                EmojiSearchEmitOutcome.ConsumedNoOp -> Unit
            }
        }
        onDispose {
            imeController.setEmitInterceptor(null)
            imeController.clearSpatialTrace()
            cleanupScope.launch {
                imeController.updateState {
                    reevaluateInputShiftState()
                }
            }
        }
    }

    val onInsertEmoji: (Emoji) -> Unit = { emoji ->
        scope.launch {
            val isPrivate = MyboardPrivacyGate.isPrivateOrSensitive(imeController.snapshotState())
            imeController.updateState {
                emitText(emoji.value.asK3String())
            }
            if (!isPrivate) {
                EmojiHistoryHelper.markEmojiUsed(prefs, emoji)
            }
        }
    }

    val surfaceStyle = rememberSnyggThemeQuery(FlorisImeUi.SmartbarSharedActionsToggle.elementName)
    val accentStyle = rememberSnyggThemeQuery(
        elementName = FlorisImeUi.MediaEmojiTab.elementName,
        selector = SnyggSelector.FOCUS,
    )
    val candidateStyle = rememberSnyggThemeQuery(FlorisImeUi.SmartbarCandidateWord.elementName)

    val pillBg = surfaceStyle.background().takeUnless { it.isUnspecified || it.alpha == 0f }
        ?: Color.Gray.copy(alpha = 0.2f)
    val pillFg = surfaceStyle.foreground().takeUnless { it.isUnspecified }
        ?: candidateStyle.foreground().takeUnless { it.isUnspecified }
        ?: Color.White
    val barFg = candidateStyle.foreground().takeUnless { it.isUnspecified } ?: pillFg
    val cursorColor = accentStyle.foreground().takeUnless { it.isUnspecified } ?: pillFg

    SnyggColumn(
        elementName = FlorisImeUi.Media.elementName,
        modifier = modifier.fillMaxWidth(),
    ) {
        // 1. Search Input Bar
        EmojiSearchHeaderBar(
            queryState = queryState,
            editVersion = editVersion,
            pillBg = pillBg,
            pillFg = pillFg,
            barFg = barFg,
            cursorColor = cursorColor,
            onBackClick = {
                interactionController.performFeedback(InteractionKind.KeyPress)
                onBackToPalette()
            },
            onClearClick = {
                interactionController.performFeedback(InteractionKind.KeyPress)
                barStateFlow.update { EmojiSearchBarState(it.query.clear(), it.editVersion + 1) }
            },
            onCursorTap = { newOffset ->
                barStateFlow.update {
                    EmojiSearchBarState(it.query.setCursorClamped(newOffset), it.editVersion + 1)
                }
            },
            onKeyboardClick = {
                interactionController.performFeedback(InteractionKind.KeyPress)
                onExitToText()
            },
        )

        // 2. Horizontal Emoji Results Strip
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(SearchResultsStripHeight),
            contentAlignment = Alignment.Center,
        ) {
            if (displayedResults.isNotEmpty()) {
                LazyRow(
                    state = resultsListState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    items(
                        items = displayedResults,
                        key = { it.emojis.first().value },
                    ) { emojiSet ->
                        SearchResultEmojiCell(
                            emojiSet = emojiSet,
                            emojiCompatInstance = emojiCompatInstance,
                            preferredSkinTone = preferredSkinTone,
                            onEmojiInput = onInsertEmoji,
                        )
                    }
                }
            } else if (isIndexLoaded && queryState.text.isNotBlank()) {
                Text(
                    text = stringRes(R.string.myboard__emoji_search__no_results),
                    color = barFg.copy(alpha = 0.6f),
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // 3. Live Keyboard
        ImeKeyboardBox()
    }
}

@Composable
private fun EmojiSearchHeaderBar(
    queryState: EmojiSearchQueryState,
    editVersion: Int,
    pillBg: Color,
    pillFg: Color,
    barFg: Color,
    cursorColor: Color,
    onBackClick: () -> Unit,
    onClearClick: () -> Unit,
    onCursorTap: (Int) -> Unit,
    onKeyboardClick: () -> Unit,
) {
    var cursorVisible by remember { mutableStateOf(true) }
    LaunchedEffect(editVersion) {
        cursorVisible = true
        while (true) {
            delay(530L)
            cursorVisible = !cursorVisible
        }
    }

    val scrollState = rememberScrollState()
    var textLayoutResult by remember { mutableStateOf<TextLayoutResult?>(null) }

    // Keep cursor scrolled into view when typing or moving cursor
    LaunchedEffect(queryState.text, queryState.cursor, textLayoutResult) {
        if (queryState.text.isEmpty()) {
            textLayoutResult = null
            return@LaunchedEffect
        }
        val layout = textLayoutResult ?: return@LaunchedEffect
        val safeCursor = queryState.cursor.coerceIn(0, layout.layoutInput.text.length)
        val cursorX = runCatching { layout.getCursorRect(safeCursor).left.toInt() }.getOrDefault(0)
        val viewportWidth = scrollState.viewportSize
        if (viewportWidth > 0) {
            val target = (cursorX - viewportWidth + 24).coerceAtLeast(0)
            if (cursorX > scrollState.value + viewportWidth - 12 || cursorX < scrollState.value + 12) {
                scrollState.scrollTo(target.coerceIn(0, scrollState.maxValue))
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(FlorisImeSizing.smartbarHeight)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // Back to categorized emoji picker
        SnyggIconButton(
            elementName = FlorisImeUi.SmartbarActionKey.elementName,
            onClick = onBackClick,
            modifier = Modifier
                .sizeIn(maxHeight = FlorisImeSizing.smartbarHeight)
                .aspectRatio(1f),
        ) {
            SnyggIcon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringRes(R.string.myboard__emoji_search__back_desc),
            )
        }

        // Non-focus-stealing search query pill
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clip(SearchBarPillShape)
                .background(pillBg)
                .padding(start = 10.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Default.Search,
                contentDescription = null,
                tint = pillFg.copy(alpha = 0.7f),
                modifier = Modifier.size(18.dp),
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .horizontalScroll(scrollState)
                    .pointerInput(queryState.text) {
                        detectTapGestures { offset ->
                            val layout = textLayoutResult
                            if (layout != null && queryState.text.isNotEmpty()) {
                                val tappedOffset = layout.getOffsetForPosition(offset)
                                onCursorTap(tappedOffset)
                            } else {
                                onCursorTap(queryState.text.length)
                            }
                        }
                    },
                contentAlignment = Alignment.CenterStart,
            ) {
                if (queryState.text.isEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .width(2.dp)
                                .height(18.dp)
                                .background(if (cursorVisible) cursorColor else Color.Transparent),
                        )
                        Spacer(modifier = Modifier.width(2.dp))
                        Text(
                            text = stringRes(R.string.myboard__emoji_search__placeholder),
                            color = pillFg.copy(alpha = 0.5f),
                            fontSize = 15.sp,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                } else {
                    Box(contentAlignment = Alignment.CenterStart) {
                        Text(
                            text = queryState.text,
                            color = pillFg,
                            fontSize = 15.sp,
                            maxLines = 1,
                            softWrap = false,
                            onTextLayout = { textLayoutResult = it },
                        )
                        val cursorXPx = remember(queryState.cursor, queryState.text, textLayoutResult) {
                            val layout = textLayoutResult ?: return@remember 0
                            val safe = queryState.cursor.coerceIn(0, layout.layoutInput.text.length)
                            runCatching { layout.getCursorRect(safe).left.toInt() }.getOrDefault(0)
                        }
                        if (textLayoutResult != null) {
                            Box(
                                modifier = Modifier
                                    .offset { IntOffset(x = cursorXPx, y = 0) }
                                    .width(2.dp)
                                    .height(18.dp)
                                    .background(
                                        if (cursorVisible) cursorColor else Color.Transparent,
                                    ),
                            )
                        }
                    }
                }
            }

            if (queryState.text.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(SearchBarPillShape)
                        .clickable(onClick = onClearClick),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringRes(R.string.myboard__emoji_search__clear_desc),
                        tint = pillFg.copy(alpha = 0.8f),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        // 1-tap return directly to the text keyboard
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .clip(SearchBarPillShape)
                .clickable(onClick = onKeyboardClick)
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringRes(R.string.myboard__emoji_search__keyboard_label),
                color = barFg,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SearchResultEmojiCell(
    emojiSet: EmojiSet,
    emojiCompatInstance: EmojiCompat?,
    preferredSkinTone: EmojiSkinTone,
    onEmojiInput: (Emoji) -> Unit,
) {
    val interactionController = LocalInteractionController.current
    val base = emojiSet.base(withSkinTone = preferredSkinTone)
    val variations = emojiSet.variations(withoutSkinTone = preferredSkinTone)
    var showVariantsBox by remember(emojiSet) { mutableStateOf(false) }

    SnyggBox(
        elementName = FlorisImeUi.MediaEmojiKey.elementName,
        modifier = Modifier
            .size(SearchEmojiCellSize)
            .pointerInput(base, variations) {
                detectTapGestures(
                    onPress = {
                        interactionController.performFeedback(InteractionKind.KeyPress)
                    },
                    onTap = {
                        onEmojiInput(base)
                    },
                    onLongPress = {
                        if (variations.isNotEmpty()) {
                            interactionController.performFeedback(InteractionKind.LongPress)
                            showVariantsBox = true
                        }
                    },
                )
            },
    ) {
        EmojiText(
            modifier = Modifier.align(Alignment.Center),
            text = base.value,
            emojiCompatInstance = emojiCompatInstance,
        )
        if (variations.isNotEmpty()) {
            val style = rememberSnyggThemeQuery(FlorisImeUi.MediaEmojiKeyPopupExtendedIndicator.elementName)
            val shape = when (LocalLayoutDirection.current) {
                LayoutDirection.Ltr -> SearchVariantsTriangleLtr
                LayoutDirection.Rtl -> SearchVariantsTriangleRtl
            }
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = (-4).dp, y = (-4).dp)
                    .size(4.dp)
                    .background(style.foreground(), shape),
            )
        }

        if (showVariantsBox && variations.isNotEmpty()) {
            val emojiKeyHeight = FlorisImeSizing.smartbarHeight
            Popup(
                alignment = Alignment.TopCenter,
                offset = with(LocalDensity.current) {
                    val y = -emojiKeyHeight * ceil(variations.size / 6f)
                    IntOffset(x = 0, y = y.toPx().toInt())
                },
                onDismissRequest = { showVariantsBox = false },
            ) {
                SnyggRow(
                    elementName = FlorisImeUi.MediaEmojiKeyPopupBox.elementName,
                    modifier = Modifier.widthIn(max = SearchEmojiCellSize * 6),
                ) {
                    for (variant in variations) {
                        SnyggBox(
                            elementName = FlorisImeUi.MediaEmojiKeyPopupElement.elementName,
                            modifier = Modifier
                                .pointerInput(variant) {
                                    detectTapGestures {
                                        interactionController.performFeedback(InteractionKind.KeyPress)
                                        onEmojiInput(variant)
                                        showVariantsBox = false
                                    }
                                }
                                .width(SearchEmojiCellSize)
                                .height(emojiKeyHeight),
                        ) {
                            EmojiText(
                                modifier = Modifier.align(Alignment.Center),
                                text = variant.value,
                                emojiCompatInstance = emojiCompatInstance,
                            )
                        }
                    }
                }
            }
        }
    }
}
