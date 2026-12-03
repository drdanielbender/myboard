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

package de.teamknowledge.myboard.voice

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.teamknowledge.myboard.voice.visualizer.DotMatrixVisualizerConfig
import de.teamknowledge.myboard.voice.visualizer.DotMatrixVoiceVisualizer
import de.teamknowledge.myboard.voice.visualizer.VoiceVisualizerFeed
import dev.patrickgold.florisboard.ime.keyboard.FlorisImeSizing
import dev.patrickgold.florisboard.ime.theme.FlorisImeUi
import org.florisboard.lib.snygg.ui.SnyggIcon
import org.florisboard.lib.snygg.ui.SnyggIconButton
import org.florisboard.lib.snygg.ui.rememberSnyggThemeQuery

/**
 * Compact, minimalist Smartbar dictation strip rendered inside `SmartbarMainRow` at the exact
 * `FlorisImeSizing.smartbarHeight` while keeping the QWERTZ keyboard live underneath.
 *
 * Active dictation displays an ultra-lightweight dot-matrix sine-wave visualizer (instant voice
 * onset, direct collapse to a flat dotted line on pauses, zero idle timers, zero Smartbar recompositions).
 */
@Composable
fun MyboardVoiceSmartbar(
    uiState: VoiceUiState,
    visualizerFeed: VoiceVisualizerFeed,
    onStop: () -> Unit,
    onCancel: () -> Unit,
    onUndo: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismissNotice: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val textStyle = rememberSnyggThemeQuery(FlorisImeUi.SmartbarCandidateWord.elementName)
    val foreground = textStyle.foreground()

    Row(
        modifier = modifier
            .fillMaxWidth()
            .fillMaxHeight()
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        when (uiState) {
            is VoiceUiState.Active -> {
                SnyggIconButton(
                    elementName = FlorisImeUi.SmartbarActionKey.elementName,
                    onClick = onCancel,
                    modifier = Modifier
                        .sizeIn(maxHeight = FlorisImeSizing.smartbarHeight)
                        .aspectRatio(1f),
                ) {
                    SnyggIcon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Cancel dictation",
                    )
                }

                DotMatrixVoiceVisualizer(
                    feed = visualizerFeed,
                    config = DotMatrixVisualizerConfig.Smartbar,
                    foregroundColor = foreground,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                )

                if (uiState.canUndo) {
                    SnyggIconButton(
                        elementName = FlorisImeUi.SmartbarActionKey.elementName,
                        onClick = onUndo,
                        modifier = Modifier
                            .sizeIn(maxHeight = FlorisImeSizing.smartbarHeight)
                            .aspectRatio(1f),
                    ) {
                        SnyggIcon(
                            imageVector = Icons.AutoMirrored.Default.Undo,
                            contentDescription = "Undo last utterance",
                        )
                    }
                }

                SnyggIconButton(
                    elementName = FlorisImeUi.SmartbarActionKey.elementName,
                    onClick = onStop,
                    modifier = Modifier
                        .sizeIn(maxHeight = FlorisImeSizing.smartbarHeight)
                        .aspectRatio(1f),
                ) {
                    SnyggIcon(
                        imageVector = Icons.Default.Stop,
                        contentDescription = "Stop dictation",
                    )
                }
            }

            VoiceUiState.NoModel -> {
                SnyggIconButton(
                    elementName = FlorisImeUi.SmartbarActionKey.elementName,
                    onClick = onDismissNotice,
                    modifier = Modifier
                        .sizeIn(maxHeight = FlorisImeSizing.smartbarHeight)
                        .aspectRatio(1f),
                ) {
                    SnyggIcon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Dismiss",
                    )
                }
                Text(
                    text = "No ASR model imported — Tap for Settings",
                    color = foreground,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .clickable(onClick = onOpenSettings)
                        .padding(horizontal = 4.dp),
                )
                SnyggIconButton(
                    elementName = FlorisImeUi.SmartbarActionKey.elementName,
                    onClick = onOpenSettings,
                    modifier = Modifier
                        .sizeIn(maxHeight = FlorisImeSizing.smartbarHeight)
                        .aspectRatio(1f),
                ) {
                    SnyggIcon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = "Open Voice Settings",
                    )
                }
            }

            VoiceUiState.PermissionRequired -> {
                NoticeBar(
                    message = "Grant microphone permission to dictate…",
                    foreground = foreground,
                    onDismiss = onDismissNotice,
                )
            }

            is VoiceUiState.Blocked -> {
                NoticeBar(
                    message = uiState.reason,
                    foreground = foreground,
                    onDismiss = onDismissNotice,
                )
            }

            is VoiceUiState.Error -> {
                Icon(
                    imageVector = Icons.Default.ErrorOutline,
                    contentDescription = "Voice error",
                    tint = foreground,
                    modifier = Modifier
                        .padding(start = 6.dp)
                        .size(18.dp),
                )
                Text(
                    text = uiState.message,
                    color = foreground,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .clickable(onClick = onOpenSettings)
                        .padding(horizontal = 4.dp),
                )
                SnyggIconButton(
                    elementName = FlorisImeUi.SmartbarActionKey.elementName,
                    onClick = onDismissNotice,
                    modifier = Modifier
                        .sizeIn(maxHeight = FlorisImeSizing.smartbarHeight)
                        .aspectRatio(1f),
                ) {
                    SnyggIcon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Dismiss error",
                    )
                }
            }

            VoiceUiState.Idle -> Unit
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.NoticeBar(
    message: String,
    foreground: Color,
    onDismiss: () -> Unit,
) {
    Text(
        text = message,
        color = foreground,
        fontSize = 14.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .weight(1f)
            .padding(horizontal = 8.dp),
    )
    SnyggIconButton(
        elementName = FlorisImeUi.SmartbarActionKey.elementName,
        onClick = onDismiss,
        modifier = Modifier
            .sizeIn(maxHeight = FlorisImeSizing.smartbarHeight)
            .aspectRatio(1f),
    ) {
        SnyggIcon(
            imageVector = Icons.Default.Close,
            contentDescription = "Dismiss notice",
        )
    }
}
