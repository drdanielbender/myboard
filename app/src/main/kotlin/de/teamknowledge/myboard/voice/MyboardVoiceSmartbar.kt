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

import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.patrickgold.florisboard.ime.keyboard.FlorisImeSizing
import dev.patrickgold.florisboard.ime.theme.FlorisImeUi
import org.florisboard.lib.snygg.ui.SnyggIcon
import org.florisboard.lib.snygg.ui.SnyggIconButton
import org.florisboard.lib.snygg.ui.rememberSnyggThemeQuery

/**
 * Compact, minimalist Smartbar dictation strip rendered inside `SmartbarMainRow` at the exact
 * `FlorisImeSizing.smartbarHeight` while keeping the QWERTZ keyboard live underneath.
 *
 * Active dictation displays only a clean, slowly-updated symmetrical voice spectrum (no "Listening"
 * text and no duplicated transcript preview in the Smartbar).
 */
@Composable
fun MyboardVoiceSmartbar(
    uiState: VoiceUiState,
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

                VoiceSpectrumVisualizer(
                    bars = uiState.spectrumBars,
                    color = foreground,
                    alpha = when {
                        uiState.isTranscribing -> 0.42f
                        uiState.isLoadingModel -> 0.72f
                        else -> 0.95f
                    },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .padding(horizontal = 12.dp, vertical = 7.dp),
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

/**
 * Minimalist symmetrical capsule audio spectrum updated calmly (~3.5 Hz) to look crisp on OLED
 * while remaining low-refresh and clean on E Ink displays.
 */
@Composable
private fun VoiceSpectrumVisualizer(
    bars: List<Float>,
    color: Color,
    alpha: Float,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val count = bars.size.coerceAtLeast(1)
        val barWidthPx = 3.dp.toPx()
        val maxGapPx = 4.dp.toPx()
        val availableWidth = size.width
        val totalBarWidth = count * barWidthPx
        val gapPx = if (count > 1) {
            ((availableWidth - totalBarWidth) / (count - 1)).coerceIn(1.5.dp.toPx(), maxGapPx)
        } else {
            0f
        }
        val spectrumWidth = totalBarWidth + gapPx * (count - 1)
        val startX = ((availableWidth - spectrumWidth) / 2f).coerceAtLeast(0f)
        val centerY = size.height / 2f
        val minBarHeight = 3.dp.toPx()
        val maxBarHeight = size.height.coerceAtLeast(minBarHeight)
        val radius = CornerRadius(barWidthPx / 2f, barWidthPx / 2f)

        val half = (count - 1) / 2f
        for (i in 0 until count) {
            val energy = bars[i].coerceIn(0f, 1f)
            val distNorm = if (half > 0f) kotlin.math.abs(i - half) / half else 0f
            // Subtle idle resting curve so the spectrum looks balanced even during brief pauses.
            val restFraction = 0.14f + 0.08f * (1f - distNorm)
            val heightFraction = (restFraction + energy * (1f - restFraction)).coerceIn(0f, 1f)
            val barHeight = (minBarHeight + (maxBarHeight - minBarHeight) * heightFraction)
                .coerceAtMost(maxBarHeight)
            val x = startX + i * (barWidthPx + gapPx)
            val topY = centerY - barHeight / 2f
            val barAlpha = (alpha * (0.45f + 0.55f * (1f - distNorm * 0.45f) * (0.5f + 0.5f * energy)))
                .coerceIn(0.25f, 1f)

            drawRoundRect(
                color = color.copy(alpha = barAlpha),
                topLeft = Offset(x, topY),
                size = Size(barWidthPx, barHeight),
                cornerRadius = radius,
            )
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
