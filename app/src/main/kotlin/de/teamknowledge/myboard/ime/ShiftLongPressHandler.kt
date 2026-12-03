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
import kotlinx.coroutines.Job
import org.k3lp.lib.text.K3StringOrDescriptor
import org.k3lp.model.layer.K3LayerId

/**
 * Isolated myboard helper implementing long-press Shift for Caps Lock
 * until upstream FlorisBoard re-implements it in keyboard3.
 *
 * All methods are expected to be called while holding PointerTracker's mutation lock.
 */
class ShiftLongPressHandler {
    private var activePointerId: Long? = null
    private var longPressJob: Job? = null
    private var cancelled: Boolean = false
    private var triggered: Boolean = false

    /**
     * Begins tracking a Shift key press.
     *
     * Returns `true` if a long-press timer should be scheduled for [pointerId].
     * Does not arm when Shift started in [InputShiftState.CAPS_LOCK] (so turning Caps Lock off
     * does not accidentally re-engage it) or when the press already entered [InputShiftState.CAPS_LOCK]
     * (e.g., via double-tap or cycle mode).
     */
    fun onShiftDown(
        pointerId: Long,
        downInputShiftState: InputShiftState,
        postDownInputShiftState: InputShiftState,
    ): Boolean {
        reset()
        if (downInputShiftState == InputShiftState.CAPS_LOCK ||
            postDownInputShiftState == InputShiftState.CAPS_LOCK
        ) {
            return false
        }
        activePointerId = pointerId
        cancelled = false
        triggered = false
        return true
    }

    /**
     * Attaches the scheduled long-press timer [job] for [pointerId].
     * Cancels [job] immediately if [pointerId] is no longer pending.
     */
    fun attachJob(pointerId: Long, job: Job) {
        if (activePointerId != pointerId || cancelled || triggered) {
            job.cancel()
            return
        }
        longPressJob?.cancel()
        longPressJob = job
    }

    /**
     * Invoked when the long-press timeout elapses for [pointerId].
     * Returns `true` if Caps Lock should be activated now.
     */
    fun onTimeout(pointerId: Long): Boolean {
        if (activePointerId != pointerId || cancelled || triggered) {
            return false
        }
        longPressJob = null
        triggered = true
        return true
    }

    /**
     * Returns `true` if [pointerId] has already activated Caps Lock via long-press.
     */
    fun isTriggered(pointerId: Long): Boolean {
        return activePointerId == pointerId && triggered
    }

    /**
     * Cancels a pending Shift long-press when the pointer enters peek-drag mode.
     * Returns `true` if Caps Lock had already triggered for [pointerId] (so peek-drag should be suppressed).
     */
    fun onPeekMove(pointerId: Long): Boolean {
        if (activePointerId != pointerId) return false
        if (triggered) return true
        cancelled = true
        longPressJob?.cancel()
        longPressJob = null
        return false
    }

    /**
     * Cancels any pending Shift long-press when another key is pressed (e.g., Shift+key chord).
     * Preserves [triggered] if Caps Lock had already engaged prior to the second key press.
     */
    fun onOtherKeyDown() {
        if (triggered) return
        cancelled = true
        longPressJob?.cancel()
        longPressJob = null
    }

    /**
     * Finishes tracking for [pointerId] on pointer up.
     * Returns `true` if Caps Lock was activated by this Shift long-press (so release must not
     * revert shift state and must not seed a subsequent double-tap).
     */
    fun onShiftUp(pointerId: Long): Boolean {
        if (activePointerId != pointerId) return false
        val wasTriggered = triggered
        reset()
        return wasTriggered
    }

    /**
     * Cancels tracking for [pointerId] when the peek pointer is cancelled.
     * Returns `true` if Caps Lock had already activated before cancellation.
     */
    fun onCancel(pointerId: Long): Boolean {
        if (activePointerId != pointerId) return false
        val wasTriggered = triggered
        reset()
        return wasTriggered
    }

    fun reset() {
        longPressJob?.cancel()
        longPressJob = null
        activePointerId = null
        cancelled = false
        triggered = false
    }

    companion object {
        /**
         * Resolves the long-press key hint for a key, adding [ImeIcons.ShiftLock] on Shift keys
         * when long-press hints are enabled and the key has no explicit popup hint.
         */
        fun resolveLongPressKeyHint(
            isShiftKey: Boolean,
            layerId: K3LayerId,
            existingHint: K3StringOrDescriptor?,
            longPressKeyHintEnabled: Boolean,
        ): K3StringOrDescriptor? {
            if (!longPressKeyHintEnabled) return null
            if (existingHint != null) return existingHint
            if (isShiftKey && layerId != ImeLayerIds.Caps) {
                return ImeIcons.ShiftLock
            }
            return null
        }

        /**
         * Returns the effective long-press key hint to display for the current [inputShiftState].
         * Hides the Caps Lock hint on Shift keys while Caps Lock is already active.
         */
        fun effectiveLongPressKeyHint(
            isShiftKey: Boolean,
            longPressKeyHint: K3StringOrDescriptor?,
            inputShiftState: InputShiftState,
        ): K3StringOrDescriptor? {
            if (isShiftKey && longPressKeyHint == ImeIcons.ShiftLock && inputShiftState == InputShiftState.CAPS_LOCK) {
                return null
            }
            return longPressKeyHint
        }
    }
}
