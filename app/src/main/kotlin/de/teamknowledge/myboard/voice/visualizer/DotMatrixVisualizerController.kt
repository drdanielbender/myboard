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

import android.os.Handler
import android.os.Looper
import kotlin.math.abs

/**
 * Coarse voice-session mode supplied by [de.teamknowledge.myboard.voice.MyboardVoiceController].
 */
enum class VoiceVisualizerMode {
    INACTIVE,
    LISTENING,
    PROCESSING,
}

/**
 * Visualizer state machine states.
 *
 * Only [LISTENING_ACTIVE] schedules periodic animation frames. All static states (`INACTIVE`,
 * `LISTENING_SILENCE`, `PROCESSING`) schedule zero periodic wakeups.
 */
enum class DotMatrixVisualizerState {
    INACTIVE,
    LISTENING_SILENCE,
    LISTENING_ACTIVE,
    PROCESSING,
}

/**
 * Listener receiving real-time coalesced state and target amplitude (`0f..1f`) updates.
 */
fun interface VoiceVisualizerSignalListener {
    fun onSignalUpdated(state: DotMatrixVisualizerState, targetAmplitude: Float)
}

/**
 * Lightweight, allocation-free signal bridge between [de.teamknowledge.myboard.voice.MyboardVoiceController]
 * and [DotMatrixVoiceVisualizer].
 *
 * Isolates live microphone amplitude updates from `VoiceUiState` so surrounding Smartbar buttons
 * and layout never recompose while speaking.
 */
class VoiceVisualizerFeed(
    amplitudeConfig: VoiceAmplitudeConfig = VoiceAmplitudeConfig(),
) {
    private val lock = Any()
    private val processor = VoiceAmplitudeProcessor(amplitudeConfig)

    private var mode: VoiceVisualizerMode = VoiceVisualizerMode.INACTIVE
    private var state: DotMatrixVisualizerState = DotMatrixVisualizerState.INACTIVE
    private var targetAmplitude: Float = 0f
    private var listener: VoiceVisualizerSignalListener? = null

    val currentState: DotMatrixVisualizerState
        get() = synchronized(lock) { state }

    val currentAmplitude: Float
        get() = synchronized(lock) { targetAmplitude }

    fun setListener(newListener: VoiceVisualizerSignalListener?) {
        val snapshotState: DotMatrixVisualizerState
        val snapshotAmp: Float
        synchronized(lock) {
            listener = newListener
            snapshotState = state
            snapshotAmp = targetAmplitude
        }
        newListener?.onSignalUpdated(snapshotState, snapshotAmp)
    }

    fun setMode(newMode: VoiceVisualizerMode) {
        val target: VoiceVisualizerSignalListener?
        val nextState: DotMatrixVisualizerState
        synchronized(lock) {
            if (mode == newMode) return
            mode = newMode
            processor.reset()
            nextState = when (newMode) {
                VoiceVisualizerMode.INACTIVE -> DotMatrixVisualizerState.INACTIVE
                VoiceVisualizerMode.LISTENING -> DotMatrixVisualizerState.LISTENING_SILENCE
                VoiceVisualizerMode.PROCESSING -> DotMatrixVisualizerState.PROCESSING
            }
            if (state == nextState && targetAmplitude == 0f) return
            state = nextState
            targetAmplitude = 0f
            target = listener
        }
        target?.onSignalUpdated(nextState, 0f)
    }

    /**
     * Feeds an already-computed normalized RMS amplitude (`0f..1f`) from the microphone capture loop.
     * Performs zero heap allocations and suppresses listener notifications during steady silence.
     */
    fun onRmsSample(rms: Float) {
        val target: VoiceVisualizerSignalListener?
        val nextState: DotMatrixVisualizerState
        val nextAmp: Float
        synchronized(lock) {
            if (mode != VoiceVisualizerMode.LISTENING) return
            nextAmp = processor.onRmsSample(rms)
            nextState = if (nextAmp > 0f) {
                DotMatrixVisualizerState.LISTENING_ACTIVE
            } else {
                DotMatrixVisualizerState.LISTENING_SILENCE
            }
            if (state == nextState && abs(nextAmp - targetAmplitude) < 0.005f) return
            state = nextState
            targetAmplitude = nextAmp
            target = listener
        }
        target?.onSignalUpdated(nextState, nextAmp)
    }
}

/**
 * Single-shot delayed scheduler abstraction for deterministic JVM testing without Android Looper.
 */
interface DotMatrixScheduler {
    fun schedule(delayMs: Long, runnable: Runnable)
    fun cancel(runnable: Runnable)
}

/**
 * Main-looper [DotMatrixScheduler] backed by a single [Handler].
 */
class MainHandlerDotMatrixScheduler(
    private val handler: Handler = Handler(Looper.getMainLooper()),
) : DotMatrixScheduler {
    override fun schedule(delayMs: Long, runnable: Runnable) {
        if (delayMs <= 0L) {
            handler.post(runnable)
        } else {
            handler.postDelayed(runnable, delayMs)
        }
    }

    override fun cancel(runnable: Runnable) {
        handler.removeCallbacks(runnable)
    }
}

/**
 * Event-driven, zero-allocation frame controller driving [DotMatrixSineEngine].
 *
 * Guarantees:
 * - Instant visual response on voice onset (zero startup lockout).
 * - Smooth, fluid wave animation at `<= 1000 / frameIntervalMs` FPS ONLY while voice amplitude or
 *   collapse decay is non-zero.
 * - Direct, swift collapse to a crisp flat dotted line when speaking pauses (~150 ms decay),
 *   immediately cancelling all timers so silence produces zero periodic wakeups and zero redraws.
 * - Identical frames never trigger a Canvas invalidation.
 * - Zero background activity while hidden or backgrounded.
 */
class DotMatrixVisualizerController(
    val engine: DotMatrixSineEngine,
    private val scheduler: DotMatrixScheduler,
    private val uptimeClockMs: () -> Long,
    private val onFrameCommitted: () -> Unit,
    val frameIntervalMs: Long = DEFAULT_FRAME_INTERVAL_MS,
) : VoiceVisualizerSignalListener {

    init {
        require(frameIntervalMs >= 16L) { "frameIntervalMs must be >= 16" }
    }

    private val lock = Any()
    private val tickRunnable = Runnable { onScheduledTick() }

    private var isVisible: Boolean = false
    private var signalState: DotMatrixVisualizerState = DotMatrixVisualizerState.INACTIVE
    private var targetAmplitude: Float = 0f
    private var displayAmplitude: Float = 0f
    private var lastFrameUptimeMs: Long = NEVER_RENDERED
    private var isScheduled: Boolean = false

    @Volatile
    var renderedFrameCount: Long = 0L
        private set

    @Volatile
    var skippedIdenticalCount: Long = 0L
        private set

    val hasPendingUpdate: Boolean
        get() = synchronized(lock) { isScheduled }

    val currentDisplayAmplitude: Float
        get() = synchronized(lock) { displayAmplitude }

    /**
     * Updates visibility/lifecycle active status (called on the main/UI thread).
     * Immediately cancels pending updates when hidden or backgrounded.
     */
    fun setVisible(visible: Boolean) {
        var emitNow = false

        synchronized(lock) {
            if (isVisible == visible) return
            isVisible = visible

            if (!visible) {
                if (isScheduled) {
                    isScheduled = false
                    scheduler.cancel(tickRunnable)
                }
                return
            }

            val now = uptimeClockMs()
            if (signalState == DotMatrixVisualizerState.LISTENING_ACTIVE || displayAmplitude > 0f) {
                if (targetAmplitude > displayAmplitude) {
                    displayAmplitude = maxOf(targetAmplitude, ONSET_MIN_AMP)
                }
                emitNow = engine.renderWaveFrame(displayAmplitude, dtMs = frameIntervalMs)
                if (emitNow) {
                    renderedFrameCount++
                }
                lastFrameUptimeMs = now
                if (displayAmplitude > DotMatrixSineEngine.FLAT_THRESHOLD || targetAmplitude > 0f) {
                    isScheduled = true
                    scheduler.schedule(frameIntervalMs, tickRunnable)
                }
            } else {
                emitNow = renderStaticStateLocked(signalState)
                if (emitNow) {
                    renderedFrameCount++
                }
                // Do not lock out immediate voice onset right after initial static mount.
                lastFrameUptimeMs = NEVER_RENDERED
            }
        }

        if (emitNow) {
            onFrameCommitted()
        }
    }

    /**
     * Receives coalesced state & target amplitude updates (safe from audio/background threads).
     */
    override fun onSignalUpdated(state: DotMatrixVisualizerState, targetAmplitude: Float) {
        synchronized(lock) {
            val prevState = this.signalState
            this.signalState = state
            this.targetAmplitude = if (state == DotMatrixVisualizerState.LISTENING_ACTIVE) {
                targetAmplitude.coerceIn(0f, 1f)
            } else {
                0f
            }

            if (!isVisible) return

            // If a frame tick is already queued, coalesce into the latest state/amplitude.
            if (isScheduled) return

            val now = uptimeClockMs()
            if (state == DotMatrixVisualizerState.LISTENING_ACTIVE) {
                // Instant voice onset: schedule immediately (0 ms) when waking from silence!
                val delay = if (displayAmplitude <= 0f || lastFrameUptimeMs == NEVER_RENDERED) {
                    0L
                } else {
                    remainingIntervalLocked(now)
                }
                isScheduled = true
                scheduler.schedule(delay, tickRunnable)
            } else if (prevState != state || displayAmplitude > 0f) {
                // Non-listening transition (INACTIVE / PROCESSING) or collapsing to flat line.
                val delay = if (state == DotMatrixVisualizerState.PROCESSING || state == DotMatrixVisualizerState.INACTIVE) {
                    0L
                } else {
                    remainingIntervalLocked(now)
                }
                isScheduled = true
                scheduler.schedule(delay, tickRunnable)
            }
        }
    }

    fun dispose() {
        setVisible(false)
    }

    private fun onScheduledTick() {
        var emitNow = false

        synchronized(lock) {
            if (!isScheduled || !isVisible) {
                isScheduled = false
                return
            }

            val now = uptimeClockMs()
            val dtMs = if (lastFrameUptimeMs == NEVER_RENDERED) {
                frameIntervalMs
            } else {
                (now - lastFrameUptimeMs).coerceAtLeast(0L)
            }

            // Guard against early timer wakeups only during steady animation (not immediate onset/mode change).
            val isImmediateOnset = signalState == DotMatrixVisualizerState.LISTENING_ACTIVE && displayAmplitude <= 0f
            val isStaticModeSwitch = signalState == DotMatrixVisualizerState.PROCESSING ||
                signalState == DotMatrixVisualizerState.INACTIVE
            if (!isImmediateOnset && !isStaticModeSwitch &&
                lastFrameUptimeMs != NEVER_RENDERED && dtMs < frameIntervalMs
            ) {
                scheduler.schedule(frameIntervalMs - dtMs, tickRunnable)
                return
            }

            when (signalState) {
                DotMatrixVisualizerState.INACTIVE,
                DotMatrixVisualizerState.PROCESSING,
                -> {
                    displayAmplitude = 0f
                    emitNow = renderStaticStateLocked(signalState)
                    if (emitNow) {
                        renderedFrameCount++
                    } else {
                        skippedIdenticalCount++
                    }
                    lastFrameUptimeMs = NEVER_RENDERED
                    isScheduled = false
                }

                DotMatrixVisualizerState.LISTENING_ACTIVE,
                DotMatrixVisualizerState.LISTENING_SILENCE,
                -> {
                    val target = targetAmplitude
                    if (target > displayAmplitude) {
                        // Instant-feeling snappy lift on speech onset and vocal peaks.
                        val lifted = displayAmplitude + (target - displayAmplitude) * FRAME_ATTACK_BLEND
                        displayAmplitude = if (displayAmplitude <= 0f) {
                            maxOf(lifted, ONSET_MIN_AMP)
                        } else {
                            lifted
                        }
                    } else if (target < displayAmplitude) {
                        // Fast, crisp collapse directly back to a flat line during pauses (~150 ms).
                        val steps = (dtMs.toFloat() / DEFAULT_FRAME_INTERVAL_MS.toFloat()).coerceIn(0.5f, 4f)
                        val decay = fastPow(FRAME_RELEASE_DECAY, steps)
                        val next = target + (displayAmplitude - target) * decay
                        displayAmplitude = if (target <= 0f && next < DotMatrixSineEngine.FLAT_THRESHOLD) {
                            0f
                        } else {
                            next
                        }
                    }

                    val stepDt = if (isImmediateOnset) frameIntervalMs else dtMs.coerceAtLeast(frameIntervalMs)
                    emitNow = engine.renderWaveFrame(displayAmplitude, stepDt)
                    if (emitNow) {
                        renderedFrameCount++
                    } else {
                        skippedIdenticalCount++
                    }

                    if (displayAmplitude > DotMatrixSineEngine.FLAT_THRESHOLD || target > 0f) {
                        lastFrameUptimeMs = now
                        // Schedule next single frame strictly frameIntervalMs ahead (no catch-up).
                        scheduler.schedule(frameIntervalMs, tickRunnable)
                    } else {
                        // Collapsed completely to flat line -> suspend all periodic wakeups!
                        displayAmplitude = 0f
                        lastFrameUptimeMs = NEVER_RENDERED
                        isScheduled = false
                    }
                }
            }
        }

        if (emitNow) {
            onFrameCommitted()
        }
    }

    private fun remainingIntervalLocked(now: Long): Long {
        if (lastFrameUptimeMs == NEVER_RENDERED) return 0L
        val elapsed = now - lastFrameUptimeMs
        return if (elapsed >= frameIntervalMs) 0L else (frameIntervalMs - elapsed)
    }

    private fun renderStaticStateLocked(targetState: DotMatrixVisualizerState): Boolean = when (targetState) {
        DotMatrixVisualizerState.INACTIVE -> engine.renderInactivePattern()
        DotMatrixVisualizerState.LISTENING_SILENCE -> engine.renderFlatLine()
        DotMatrixVisualizerState.PROCESSING -> engine.renderProcessingPattern()
        DotMatrixVisualizerState.LISTENING_ACTIVE -> engine.renderWaveFrame(displayAmplitude, frameIntervalMs)
    }

    companion object {
        /** ~30 FPS during active speech & pause collapse; 0 FPS once flat/silent/hidden. */
        const val DEFAULT_FRAME_INTERVAL_MS: Long = 33L

        /** Optional ultra-low-refresh 4 FPS cap for E-Ink panels. */
        const val EINK_FRAME_INTERVAL_MS: Long = 250L

        private const val NEVER_RENDERED: Long = Long.MIN_VALUE
        private const val FRAME_ATTACK_BLEND: Float = 0.82f
        private const val FRAME_RELEASE_DECAY: Float = 0.56f
        private const val ONSET_MIN_AMP: Float = 0.24f

        private fun fastPow(base: Float, exp: Float): Float {
            // Simple linear-piecewise / multiply approximation avoids heavy pow for small step counts.
            val whole = exp.toInt()
            var acc = 1f
            for (i in 0 until whole) acc *= base
            val frac = exp - whole
            if (frac > 0.001f) {
                acc *= 1f - frac * (1f - base)
            }
            return acc
        }
    }
}
