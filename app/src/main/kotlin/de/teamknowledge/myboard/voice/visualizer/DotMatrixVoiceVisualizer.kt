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

package de.teamknowledge.myboard.voice.visualizer

import android.graphics.Paint
import android.os.SystemClock
import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.roundToInt

/**
 * Monochromatic ink defaults for light and dark themes when no host theme foreground is supplied.
 */
object DotMatrixColors {
    val LightForeground = Color(0xFF292925)
    val DarkForeground = Color(0xFFEEEDE7)
}

/**
 * Configurable visual and rate parameters for [DotMatrixVoiceVisualizer].
 */
@Immutable
data class DotMatrixVisualizerConfig(
    val gridSpec: DotMatrixGridSpec = DotMatrixGridSpec.Smartbar,
    val dotDiameter: Dp = 1.5.dp,
    val dotSpacing: Dp = 3.0.dp,
    val frameIntervalMs: Long = DotMatrixVisualizerController.DEFAULT_FRAME_INTERVAL_MS,
    val antiAlias: Boolean = true,
) {
    init {
        require(dotDiameter > 0.dp) { "dotDiameter must be > 0.dp" }
        require(dotSpacing > dotDiameter) { "dotSpacing must be > dotDiameter" }
        require(frameIntervalMs >= 16L) { "frameIntervalMs must be >= 16" }
    }

    companion object {
        /**
         * Snappy Smartbar preset adapted to `FlorisImeSizing.smartbarHeight` (~40-48 dp):
         * 77 x 13 fixed Cartesian matrix, crisp 1.5 dp circular dots, instant voice onset,
         * direct collapse to a flat line on pauses (~30 FPS active, 0 FPS flat/silent/hidden).
         */
        val Smartbar = DotMatrixVisualizerConfig(
            gridSpec = DotMatrixGridSpec.Smartbar,
            dotDiameter = 1.5.dp,
            dotSpacing = 3.0.dp,
            frameIntervalMs = DotMatrixVisualizerController.DEFAULT_FRAME_INTERVAL_MS,
            antiAlias = true,
        )

        /** Low-refresh 4 FPS E-Ink preset (250 ms interval, 0 FPS during silence). */
        val EInk = DotMatrixVisualizerConfig(
            gridSpec = DotMatrixGridSpec.Smartbar,
            dotDiameter = 1.3.dp,
            dotSpacing = 3.2.dp,
            frameIntervalMs = DotMatrixVisualizerController.EINK_FRAME_INTERVAL_MS,
            antiAlias = true,
        )

        /** Standalone 64-80 dp voice surface preset (101 x 17). */
        val Standalone = DotMatrixVisualizerConfig(
            gridSpec = DotMatrixGridSpec.Standalone,
            dotDiameter = 1.5.dp,
            dotSpacing = 3.2.dp,
            frameIntervalMs = DotMatrixVisualizerController.DEFAULT_FRAME_INTERVAL_MS,
            antiAlias = true,
        )
    }
}

/**
 * Optional hook for device-specific documented E-Ink regional refresh APIs.
 * Defaults to [NoOp] for graceful fallback on conventional Android displays.
 */
fun interface EinkRefreshHook {
    fun onRegionUpdated(view: View, left: Int, top: Int, right: Int, bottom: Int)

    companion object {
        val NoOp = EinkRefreshHook { _, _, _, _, _ -> }
    }
}

/**
 * Preallocated, zero-steady-state-allocation draw cache for [DotMatrixVoiceVisualizer].
 */
internal class DotMatrixDrawCache(
    val engine: DotMatrixSineEngine,
) {
    val colX = FloatArray(engine.columns)
    val rowY = FloatArray(engine.rows)
    val pointBuffer = FloatArray(engine.columns * engine.rows * 2)
    val paint = Paint().apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        isDither = false
    }

    private var cachedWidth: Float = -1f
    private var cachedHeight: Float = -1f
    private var cachedDotDiameterPx: Float = -1f
    private var cachedPreferredSpacingPx: Float = -1f
    private var cachedFrameVersion: Int = -1
    var cachedFloatCount: Int = 0
        private set

    fun prepareForDraw(
        widthPx: Float,
        heightPx: Float,
        dotDiameterPx: Float,
        preferredSpacingPx: Float,
        colorArgb: Int,
        antiAlias: Boolean,
        frameVersion: Int,
    ): Boolean {
        if (widthPx <= 0f || heightPx <= 0f || frameVersion < 0) {
            return false
        }

        val geometryChanged = widthPx != cachedWidth ||
            heightPx != cachedHeight ||
            dotDiameterPx != cachedDotDiameterPx ||
            preferredSpacingPx != cachedPreferredSpacingPx

        if (geometryChanged) {
            recomputeGridCoordinates(widthPx, heightPx, dotDiameterPx, preferredSpacingPx)
            cachedWidth = widthPx
            cachedHeight = heightPx
            cachedDotDiameterPx = dotDiameterPx
            cachedPreferredSpacingPx = preferredSpacingPx
            cachedFrameVersion = -1
        }

        if (paint.color != colorArgb) {
            paint.color = colorArgb
        }
        if (paint.isAntiAlias != antiAlias) {
            paint.isAntiAlias = antiAlias
        }

        if (frameVersion != cachedFrameVersion) {
            cachedFloatCount = engine.fillActivePoints(colX, rowY, pointBuffer)
            cachedFrameVersion = frameVersion
        }
        return cachedFloatCount > 0
    }

    private fun recomputeGridCoordinates(
        widthPx: Float,
        heightPx: Float,
        dotDiameterPx: Float,
        preferredSpacingPx: Float,
    ) {
        val cols = engine.columns
        val rows = engine.rows
        val availW = (widthPx - dotDiameterPx).coerceAtLeast(0f)
        val availH = (heightPx - dotDiameterPx).coerceAtLeast(0f)
        val pitchW = if (cols > 1) availW / (cols - 1) else preferredSpacingPx
        val pitchH = if (rows > 1) availH / (rows - 1) else preferredSpacingPx
        val pitch = minOf(preferredSpacingPx, pitchW, pitchH).coerceAtLeast(1f)

        val gridW = pitch * (cols - 1)
        val gridH = pitch * (rows - 1)
        val originX = (widthPx - gridW) * 0.5f
        val originY = (heightPx - gridH) * 0.5f

        for (c in 0 until cols) {
            colX[c] = originX + c * pitch
        }
        for (r in 0 until rows) {
            rowY[r] = originY + r * pitch
        }

        paint.strokeWidth = dotDiameterPx.coerceAtMost(pitch * 0.72f).coerceAtLeast(1f)
    }
}

/**
 * Ultra-lightweight, voice-reactive dot-matrix sine-wave visualizer.
 *
 * - Synthesizes three clean, organic, counter-flowing sine waves on a strictly fixed Cartesian dot
 *   matrix using a 2 KiB sine lookup table (zero runtime `Math.sin`, zero per-frame allocations).
 * - Responds immediately on voice onset and collapses swiftly to a crisp flat dotted line on pause,
 *   suspending all timers immediately when silent, processing, inactive, or hidden.
 * - Isolates draw state inside the Canvas draw lambda so surrounding Smartbar UI never recomposes.
 */
@Composable
fun DotMatrixVoiceVisualizer(
    feed: VoiceVisualizerFeed,
    modifier: Modifier = Modifier,
    config: DotMatrixVisualizerConfig = DotMatrixVisualizerConfig.Smartbar,
    foregroundColor: Color = Color.Unspecified,
    einkRefreshHook: EinkRefreshHook = EinkRefreshHook.NoOp,
) {
    val isDark = isSystemInDarkTheme()
    val resolvedColor = if (foregroundColor != Color.Unspecified) {
        foregroundColor.copy(alpha = 1f)
    } else if (isDark) {
        DotMatrixColors.DarkForeground
    } else {
        DotMatrixColors.LightForeground
    }
    val colorArgb = resolvedColor.toArgb()

    val density = LocalDensity.current
    val dotDiameterPx = with(density) { config.dotDiameter.toPx() }
    val preferredSpacingPx = with(density) { config.dotSpacing.toPx() }

    val engine = remember(config.gridSpec) {
        DotMatrixSineEngine(config.gridSpec)
    }
    val drawCache = remember(engine) {
        DotMatrixDrawCache(engine)
    }
    val frameVersion = remember(engine) {
        mutableIntStateOf(0)
    }

    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val regionBounds = remember { IntArray(4) }

    val controller = remember(engine, config.frameIntervalMs, view, einkRefreshHook) {
        DotMatrixVisualizerController(
            engine = engine,
            scheduler = MainHandlerDotMatrixScheduler(),
            uptimeClockMs = SystemClock::uptimeMillis,
            frameIntervalMs = config.frameIntervalMs,
            onFrameCommitted = {
                frameVersion.intValue = frameVersion.intValue + 1
                if (einkRefreshHook !== EinkRefreshHook.NoOp) {
                    val left = regionBounds[0]
                    val top = regionBounds[1]
                    val right = regionBounds[2]
                    val bottom = regionBounds[3]
                    if (right > left && bottom > top) {
                        einkRefreshHook.onRegionUpdated(view, left, top, right, bottom)
                    }
                }
            },
        )
    }

    DisposableEffect(feed, controller, lifecycleOwner, view) {
        // LifecycleInputMethodService transitions ON_RESUME on onWindowShown() and ON_PAUSE on
        // onWindowHidden(), so RESUMED accurately reflects IME window visibility.
        var lifecycleActive = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        var viewAttached = view.isAttachedToWindow && view.windowVisibility == View.VISIBLE

        fun syncVisibility() {
            controller.setVisible(lifecycleActive && viewAttached)
        }

        val lifecycleObserver = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    lifecycleActive = true
                    syncVisibility()
                }
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> {
                    lifecycleActive = false
                    syncVisibility()
                }
                else -> Unit
            }
        }

        val attachListener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                viewAttached = v.windowVisibility == View.VISIBLE
                syncVisibility()
            }

            override fun onViewDetachedFromWindow(v: View) {
                viewAttached = false
                syncVisibility()
            }
        }

        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        view.addOnAttachStateChangeListener(attachListener)
        feed.setListener(controller)
        syncVisibility()

        onDispose {
            feed.setListener(null)
            view.removeOnAttachStateChangeListener(attachListener)
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            controller.dispose()
        }
    }

    val boundsModifier = if (einkRefreshHook !== EinkRefreshHook.NoOp) {
        Modifier.onGloballyPositioned { coords ->
            val rect = coords.boundsInWindow()
            regionBounds[0] = rect.left.roundToInt()
            regionBounds[1] = rect.top.roundToInt()
            regionBounds[2] = rect.right.roundToInt()
            regionBounds[3] = rect.bottom.roundToInt()
        }
    } else {
        Modifier
    }

    // Isolate draw invalidation to this Canvas RenderNode so surrounding Smartbar UI stays static.
    Canvas(
        modifier = modifier
            .then(boundsModifier)
            .graphicsLayer(),
    ) {
        // Read frameVersion ONLY inside the draw scope -> zero recompositions & zero layout passes.
        val version = frameVersion.intValue
        if (drawCache.prepareForDraw(
                widthPx = size.width,
                heightPx = size.height,
                dotDiameterPx = dotDiameterPx,
                preferredSpacingPx = preferredSpacingPx,
                colorArgb = colorArgb,
                antiAlias = config.antiAlias,
                frameVersion = version,
            )
        ) {
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.drawPoints(
                    drawCache.pointBuffer,
                    0,
                    drawCache.cachedFloatCount,
                    drawCache.paint,
                )
            }
        }
    }
}
