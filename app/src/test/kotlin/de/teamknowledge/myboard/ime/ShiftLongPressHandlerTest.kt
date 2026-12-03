/*
 * Copyright (C) 2026 myboard Contributors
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

package de.teamknowledge.myboard.ime

import dev.patrickgold.florisboard.ime.keyboard3.ImeIcons
import dev.patrickgold.florisboard.ime.keyboard3.ImeLayerIds
import dev.patrickgold.florisboard.ime.keyboard3.touch.InputShiftState
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Job
import org.k3lp.lib.text.asK3String

class ShiftLongPressHandlerTest : FunSpec({
    test("holding shift from unshifted triggers caps lock on timeout and reports triggered on up") {
        val handler = ShiftLongPressHandler()
        val job = Job()

        handler.onShiftDown(
            pointerId = 1L,
            downInputShiftState = InputShiftState.UNSHIFTED,
            postDownInputShiftState = InputShiftState.SHIFTED_MANUAL,
        ) shouldBe true
        handler.attachJob(1L, job)

        handler.isTriggered(1L) shouldBe false
        handler.onTimeout(1L) shouldBe true
        handler.isTriggered(1L) shouldBe true
        // Second timeout is ignored
        handler.onTimeout(1L) shouldBe false

        handler.onShiftUp(1L) shouldBe true
        handler.isTriggered(1L) shouldBe false
    }

    test("holding shift from auto-shifted triggers caps lock on timeout") {
        val handler = ShiftLongPressHandler()

        handler.onShiftDown(
            pointerId = 1L,
            downInputShiftState = InputShiftState.SHIFTED_AUTOMATIC,
            postDownInputShiftState = InputShiftState.UNSHIFTED,
        ) shouldBe true

        handler.onTimeout(1L) shouldBe true
        handler.onShiftUp(1L) shouldBe true
    }

    test("holding shift from manual shift when down unshifted triggers caps lock on timeout") {
        val handler = ShiftLongPressHandler()

        handler.onShiftDown(
            pointerId = 1L,
            downInputShiftState = InputShiftState.SHIFTED_MANUAL,
            postDownInputShiftState = InputShiftState.UNSHIFTED,
        ) shouldBe true

        handler.onTimeout(1L) shouldBe true
        handler.onShiftUp(1L) shouldBe true
    }

    test("does not arm when already in caps lock before press") {
        val handler = ShiftLongPressHandler()

        handler.onShiftDown(
            pointerId = 1L,
            downInputShiftState = InputShiftState.CAPS_LOCK,
            postDownInputShiftState = InputShiftState.UNSHIFTED,
        ) shouldBe false

        handler.onTimeout(1L) shouldBe false
        handler.onShiftUp(1L) shouldBe false
    }

    test("does not arm when press already transitioned to caps lock via double-tap or cycle") {
        val handler = ShiftLongPressHandler()

        handler.onShiftDown(
            pointerId = 1L,
            downInputShiftState = InputShiftState.SHIFTED_MANUAL,
            postDownInputShiftState = InputShiftState.CAPS_LOCK,
        ) shouldBe false

        handler.onTimeout(1L) shouldBe false
        handler.onShiftUp(1L) shouldBe false
    }

    test("releasing shift before timeout cancels timer job and ignores stale timeout") {
        val handler = ShiftLongPressHandler()
        val job = Job()

        handler.onShiftDown(1L, InputShiftState.UNSHIFTED, InputShiftState.SHIFTED_MANUAL) shouldBe true
        handler.attachJob(1L, job)

        handler.onShiftUp(1L) shouldBe false
        job.isCancelled shouldBe true
        handler.onTimeout(1L) shouldBe false
    }

    test("entering peek drag before timeout cancels timer job and prevents caps lock") {
        val handler = ShiftLongPressHandler()
        val job = Job()

        handler.onShiftDown(1L, InputShiftState.UNSHIFTED, InputShiftState.SHIFTED_MANUAL) shouldBe true
        handler.attachJob(1L, job)

        handler.onPeekMove(1L) shouldBe false
        job.isCancelled shouldBe true
        handler.onTimeout(1L) shouldBe false
        handler.onShiftUp(1L) shouldBe false
    }

    test("peek move after caps lock triggered reports triggered and does not cancel") {
        val handler = ShiftLongPressHandler()

        handler.onShiftDown(1L, InputShiftState.UNSHIFTED, InputShiftState.SHIFTED_MANUAL) shouldBe true
        handler.onTimeout(1L) shouldBe true

        handler.onPeekMove(1L) shouldBe true
        handler.isTriggered(1L) shouldBe true
        handler.onShiftUp(1L) shouldBe true
    }

    test("pressing another key before timeout cancels timer for shift+key chord") {
        val handler = ShiftLongPressHandler()
        val job = Job()

        handler.onShiftDown(1L, InputShiftState.UNSHIFTED, InputShiftState.SHIFTED_MANUAL) shouldBe true
        handler.attachJob(1L, job)

        handler.onOtherKeyDown()
        job.isCancelled shouldBe true
        handler.onTimeout(1L) shouldBe false
        handler.onShiftUp(1L) shouldBe false
    }

    test("pressing another key after caps lock triggered preserves triggered state until shift up") {
        val handler = ShiftLongPressHandler()

        handler.onShiftDown(1L, InputShiftState.UNSHIFTED, InputShiftState.SHIFTED_MANUAL) shouldBe true
        handler.onTimeout(1L) shouldBe true

        handler.onOtherKeyDown()
        handler.isTriggered(1L) shouldBe true
        handler.onShiftUp(1L) shouldBe true
    }

    test("cancel before timeout cancels timer and returns false; cancel after timeout returns true") {
        val handler = ShiftLongPressHandler()
        val job1 = Job()

        handler.onShiftDown(1L, InputShiftState.UNSHIFTED, InputShiftState.SHIFTED_MANUAL) shouldBe true
        handler.attachJob(1L, job1)
        handler.onCancel(1L) shouldBe false
        job1.isCancelled shouldBe true

        handler.onShiftDown(2L, InputShiftState.UNSHIFTED, InputShiftState.SHIFTED_MANUAL) shouldBe true
        handler.onTimeout(2L) shouldBe true
        handler.onCancel(2L) shouldBe true
    }

    test("new shift down cancels previous pending job") {
        val handler = ShiftLongPressHandler()
        val job1 = Job()
        val job2 = Job()

        handler.onShiftDown(1L, InputShiftState.UNSHIFTED, InputShiftState.SHIFTED_MANUAL) shouldBe true
        handler.attachJob(1L, job1)

        handler.onShiftDown(2L, InputShiftState.UNSHIFTED, InputShiftState.SHIFTED_MANUAL) shouldBe true
        job1.isCancelled shouldBe true
        handler.attachJob(2L, job2)

        handler.onTimeout(1L) shouldBe false
        handler.onTimeout(2L) shouldBe true
        handler.onShiftUp(2L) shouldBe true
    }

    test("resolveLongPressKeyHint returns ShiftLock icon for shift keys on base and shift layers when enabled") {
        ShiftLongPressHandler.resolveLongPressKeyHint(
            isShiftKey = true,
            layerId = ImeLayerIds.Base,
            existingHint = null,
            longPressKeyHintEnabled = true,
        ) shouldBe ImeIcons.ShiftLock

        ShiftLongPressHandler.resolveLongPressKeyHint(
            isShiftKey = true,
            layerId = ImeLayerIds.Shift,
            existingHint = null,
            longPressKeyHintEnabled = true,
        ) shouldBe ImeIcons.ShiftLock

        ShiftLongPressHandler.resolveLongPressKeyHint(
            isShiftKey = true,
            layerId = ImeLayerIds.Caps,
            existingHint = null,
            longPressKeyHintEnabled = true,
        ) shouldBe null
    }

    test("resolveLongPressKeyHint respects disabled hints, non-shift keys, and existing hints") {
        val numberHint = "1".asK3String()

        ShiftLongPressHandler.resolveLongPressKeyHint(
            isShiftKey = true,
            layerId = ImeLayerIds.Base,
            existingHint = null,
            longPressKeyHintEnabled = false,
        ) shouldBe null

        ShiftLongPressHandler.resolveLongPressKeyHint(
            isShiftKey = false,
            layerId = ImeLayerIds.Base,
            existingHint = numberHint,
            longPressKeyHintEnabled = true,
        ) shouldBe numberHint

        ShiftLongPressHandler.resolveLongPressKeyHint(
            isShiftKey = false,
            layerId = ImeLayerIds.Base,
            existingHint = null,
            longPressKeyHintEnabled = true,
        ) shouldBe null

        ShiftLongPressHandler.resolveLongPressKeyHint(
            isShiftKey = true,
            layerId = ImeLayerIds.Base,
            existingHint = numberHint,
            longPressKeyHintEnabled = true,
        ) shouldBe numberHint
    }

    test("effectiveLongPressKeyHint hides ShiftLock hint only when caps lock is active") {
        ShiftLongPressHandler.effectiveLongPressKeyHint(
            isShiftKey = true,
            longPressKeyHint = ImeIcons.ShiftLock,
            inputShiftState = InputShiftState.UNSHIFTED,
        ) shouldBe ImeIcons.ShiftLock

        ShiftLongPressHandler.effectiveLongPressKeyHint(
            isShiftKey = true,
            longPressKeyHint = ImeIcons.ShiftLock,
            inputShiftState = InputShiftState.SHIFTED_MANUAL,
        ) shouldBe ImeIcons.ShiftLock

        ShiftLongPressHandler.effectiveLongPressKeyHint(
            isShiftKey = true,
            longPressKeyHint = ImeIcons.ShiftLock,
            inputShiftState = InputShiftState.SHIFTED_AUTOMATIC,
        ) shouldBe ImeIcons.ShiftLock

        ShiftLongPressHandler.effectiveLongPressKeyHint(
            isShiftKey = true,
            longPressKeyHint = ImeIcons.ShiftLock,
            inputShiftState = InputShiftState.CAPS_LOCK,
        ) shouldBe null

        val numberHint = "1".asK3String()
        ShiftLongPressHandler.effectiveLongPressKeyHint(
            isShiftKey = false,
            longPressKeyHint = numberHint,
            inputShiftState = InputShiftState.CAPS_LOCK,
        ) shouldBe numberHint
    }
})
