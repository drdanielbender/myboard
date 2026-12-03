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

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.floats.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class DotMatrixVoiceVisualizerTest {

    private class FakeScheduler(var nowMs: Long = 1_000L) : DotMatrixScheduler {
        data class Pending(val dueMs: Long, val runnable: Runnable)

        val pending = mutableListOf<Pending>()
        var totalScheduledCalls = 0

        override fun schedule(delayMs: Long, runnable: Runnable) {
            totalScheduledCalls++
            pending.add(Pending(nowMs + delayMs.coerceAtLeast(0L), runnable))
        }

        override fun cancel(runnable: Runnable) {
            pending.removeAll { it.runnable === runnable }
        }

        fun advanceTo(targetMs: Long) {
            while (true) {
                val next = pending.minByOrNull { it.dueMs } ?: break
                if (next.dueMs > targetMs) break
                nowMs = next.dueMs
                pending.remove(next)
                next.runnable.run()
            }
            nowMs = targetMs
        }

        fun advanceBy(deltaMs: Long) = advanceTo(nowMs + deltaMs)
    }

    @Test
    fun `sine engine renders crisp flat line on silence, converges at edges, and fills exact grid points`() {
        val engine = DotMatrixSineEngine(DotMatrixGridSpec.Smartbar)
        val centerRow = (engine.rows - 1) / 2

        // Silence produces an exact flat horizontal dotted centerline.
        engine.renderWaveFrame(amplitude = 0f, dtMs = 33L).shouldBeTrue()
        engine.countActiveDots() shouldBe engine.columns
        for (r in 0 until engine.rows) {
            for (c in 0 until engine.columns) {
                engine.isDotActive(r, c) shouldBe (r == centerRow)
            }
        }
        // Identical flat frame is skipped.
        engine.renderWaveFrame(amplitude = 0f, dtMs = 33L).shouldBeFalse()

        // Active speech expands vertically while anchoring both horizontal edges on centerRow.
        engine.renderWaveFrame(amplitude = 0.85f, dtMs = 33L).shouldBeTrue()
        var minRow = engine.rows
        var maxRow = -1
        for (r in 0 until engine.rows) {
            engine.isDotActive(r, 0) shouldBe (r == centerRow)
            engine.isDotActive(r, engine.columns - 1) shouldBe (r == centerRow)
            for (c in 0 until engine.columns) {
                if (engine.isDotActive(r, c)) {
                    if (r < minRow) minRow = r
                    if (r > maxRow) maxRow = r
                }
            }
        }
        (maxRow - minRow) shouldBeGreaterThan 6

        // fillActivePoints emits exact fixed-grid coordinates with zero duplicates.
        val colX = FloatArray(engine.columns) { it * 10f + 5f }
        val rowY = FloatArray(engine.rows) { it * 10f + 5f }
        val out = FloatArray(engine.columns * engine.rows * 2)
        val floatCount = engine.fillActivePoints(colX, rowY, out)
        val activeDots = engine.countActiveDots()
        floatCount shouldBe activeDots * 2

        val seen = HashSet<Pair<Float, Float>>(activeDots)
        var i = 0
        while (i < floatCount) {
            seen.add(out[i] to out[i + 1]).shouldBeTrue()
            i += 2
        }
        for (r in 0 until engine.rows) {
            for (c in 0 until engine.columns) {
                seen.contains(colX[c] to rowY[r]) shouldBe engine.isDotActive(r, c)
            }
        }
    }

    @Test
    fun `amplitude processor adapts to low-gain and high-gain mics, lifts on first chunk, and collapses rapidly`() {
        // Low-gain hardware mic (silence ~0.0002, speech ~0.0012..0.0044).
        val lowGain = VoiceAmplitudeProcessor()
        repeat(5) {
            lowGain.onRmsSample(0.0002f) shouldBe 0f
            lowGain.isSpeechActive.shouldBeFalse()
        }

        // First soft speech chunk (0.0012) lifts amplitude immediately on chunk #1.
        val onset = lowGain.onRmsSample(0.0012f)
        onset shouldBeGreaterThan 0.35f
        lowGain.isSpeechActive.shouldBeTrue()
        lowGain.onRmsSample(0.0044f) shouldBeGreaterThan 0.90f

        // Sudden pause collapses swiftly back to 0f within <= 6 chunks (~190 ms).
        var chunksToFlat = 0
        while (lowGain.targetAmplitude > 0f && chunksToFlat < 12) {
            lowGain.onRmsSample(0.0002f)
            chunksToFlat++
        }
        lowGain.targetAmplitude shouldBe 0f
        chunksToFlat shouldBeLessThanOrEqual 6

        // High-gain phone mic (stationary ambient 0.0020, speech 0.04..0.12).
        val highGain = VoiceAmplitudeProcessor()
        repeat(24) { highGain.onRmsSample(0.0020f) }
        highGain.targetAmplitude shouldBe 0f
        highGain.onRmsSample(0.06f) shouldBeGreaterThan 0.90f
        repeat(6) { highGain.onRmsSample(0.0020f) }
        highGain.targetAmplitude shouldBe 0f
    }

    @Test
    fun `controller responds immediately on voice onset, collapses directly to flat line, and stops timers`() {
        val engine = DotMatrixSineEngine(DotMatrixGridSpec.Smartbar)
        val scheduler = FakeScheduler(nowMs = 1_000L)
        val renderTimes = mutableListOf<Long>()

        val controller = DotMatrixVisualizerController(
            engine = engine,
            scheduler = scheduler,
            uptimeClockMs = { scheduler.nowMs },
            frameIntervalMs = 33L,
            onFrameCommitted = { renderTimes.add(scheduler.nowMs) },
        )

        val feed = VoiceVisualizerFeed()
        feed.setMode(VoiceVisualizerMode.LISTENING)
        feed.setListener(controller)

        // Mount during silence -> renders flat line once, schedules ZERO timers.
        controller.setVisible(true)
        renderTimes.size shouldBe 1
        engine.countActiveDots() shouldBe engine.columns
        scheduler.pending.size shouldBe 0

        // Voice arrives just 20 ms after startup -> immediate onset with ZERO startup lockout!
        scheduler.advanceBy(20L)
        val onsetTime = scheduler.nowMs
        feed.onRmsSample(0.07f)
        scheduler.pending.size shouldBe 1
        scheduler.pending.first().dueMs shouldBe onsetTime // delay == 0 ms!
        scheduler.advanceBy(0L)
        renderTimes.last() shouldBe onsetTime
        controller.currentDisplayAmplitude shouldBeGreaterThan 0.2f

        // Sustain speech across 32 ms chunks -> smooth flowing animation, coalesced to <= 1 pending task.
        val activeStartIdx = renderTimes.size
        repeat(12) {
            scheduler.advanceBy(32L)
            feed.onRmsSample(0.08f)
            scheduler.pending.size shouldBeLessThanOrEqual 1
        }
        renderTimes.size shouldBeGreaterThan activeStartIdx + 4

        // Pause speaking -> collapses directly back to a flat dotted line within ~250 ms and stops ALL timers!
        val pauseStart = scheduler.nowMs
        repeat(10) {
            scheduler.advanceBy(32L)
            feed.onRmsSample(0.0002f)
        }
        controller.currentDisplayAmplitude shouldBe 0f
        engine.countActiveDots() shouldBe engine.columns // flat horizontal centerline
        scheduler.pending.size shouldBe 0
        controller.hasPendingUpdate.shouldBeFalse()
        (renderTimes.last() - pauseStart) shouldBeLessThanOrEqual 300L

        // Extended silence -> ZERO additional renders or timer wakeups.
        val rendersAfterCollapse = renderTimes.size
        val schedulesAfterCollapse = scheduler.totalScheduledCalls
        repeat(20) {
            scheduler.advanceBy(32L)
            feed.onRmsSample(0.0002f)
        }
        renderTimes.size shouldBe rendersAfterCollapse
        scheduler.totalScheduledCalls shouldBe schedulesAfterCollapse
        scheduler.pending.size shouldBe 0

        // Hide while speaking -> immediately cancels pending callback.
        feed.onRmsSample(0.10f)
        scheduler.pending.size shouldBe 1
        controller.setVisible(false)
        scheduler.pending.size shouldBe 0
        controller.hasPendingUpdate.shouldBeFalse()

        // Re-show and switch to PROCESSING -> renders static processing cadence, zero timers.
        controller.setVisible(true)
        feed.setMode(VoiceVisualizerMode.PROCESSING)
        scheduler.advanceBy(100L)
        scheduler.pending.size shouldBe 0
        controller.hasPendingUpdate.shouldBeFalse()
    }

    @Test
    fun `eink 4 FPS preset enforces strict 250 ms frame spacing during active speech`() {
        val engine = DotMatrixSineEngine(DotMatrixGridSpec.Smartbar)
        val scheduler = FakeScheduler(nowMs = 2_000L)
        val renderTimes = mutableListOf<Long>()

        val controller = DotMatrixVisualizerController(
            engine = engine,
            scheduler = scheduler,
            uptimeClockMs = { scheduler.nowMs },
            frameIntervalMs = DotMatrixVisualizerController.EINK_FRAME_INTERVAL_MS,
            onFrameCommitted = { renderTimes.add(scheduler.nowMs) },
        )

        val feed = VoiceVisualizerFeed()
        feed.setMode(VoiceVisualizerMode.LISTENING)
        feed.setListener(controller)
        controller.setVisible(true)

        // Drive 1.5 seconds of active 32 ms audio chunks.
        val activeTimes = mutableListOf<Long>()
        val startCount = renderTimes.size
        repeat(48) {
            feed.onRmsSample(0.09f)
            scheduler.advanceBy(32L)
        }
        activeTimes.addAll(renderTimes.drop(startCount))
        activeTimes.size shouldBeGreaterThan 3
        for (i in 1 until activeTimes.size) {
            (activeTimes[i] - activeTimes[i - 1]) shouldBeGreaterThanOrEqual 250L
        }
    }
}
