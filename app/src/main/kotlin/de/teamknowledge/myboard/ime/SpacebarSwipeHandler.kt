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

import kotlin.math.abs

/**
 * Configuration for horizontal spacebar cursor-swipe movement.
 */
data class SpacebarSwipeConfig(
    val enabledLeft: Boolean,
    val enabledRight: Boolean,
    val activationThresholdPx: Float,
    val stepDistancePx: Float,
) {
    val isEnabled: Boolean
        get() = (enabledLeft || enabledRight) && activationThresholdPx > 0f && stepDistancePx > 0f

    companion object {
        val Disabled = SpacebarSwipeConfig(
            enabledLeft = false,
            enabledRight = false,
            activationThresholdPx = 0f,
            stepDistancePx = 0f,
        )

        fun fromThresholdPx(
            thresholdPx: Float,
            enabledLeft: Boolean,
            enabledRight: Boolean,
        ): SpacebarSwipeConfig {
            return SpacebarSwipeConfig(
                enabledLeft = enabledLeft,
                enabledRight = enabledRight,
                activationThresholdPx = thresholdPx / 2f,
                stepDistancePx = thresholdPx / 4f,
            )
        }
    }
}

sealed interface SpacebarSwipeMoveResult {
    data object NotActive : SpacebarSwipeMoveResult
    data class Active(
        val justActivated: Boolean,
        val cursorDelta: Int,
    ) : SpacebarSwipeMoveResult
}

/**
 * Isolated myboard helper implementing horizontal spacebar cursor movement
 * until upstream FlorisBoard re-implements swipe gestures in keyboard3.
 */
class SpacebarSwipeHandler(
    private val config: SpacebarSwipeConfig,
) {
    private var activePointerId: Long? = null
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var anchorX: Float = 0f
    private var isSwiping: Boolean = false

    fun onDown(pointerId: Long, x: Float, y: Float, isSpaceKey: Boolean) {
        reset()
        if (!config.isEnabled || !isSpaceKey) return
        activePointerId = pointerId
        downX = x
        downY = y
        anchorX = x
        isSwiping = false
    }

    fun onMove(pointerId: Long, x: Float, y: Float): SpacebarSwipeMoveResult {
        if (activePointerId != pointerId) return SpacebarSwipeMoveResult.NotActive
        val stepPx = config.stepDistancePx.coerceAtLeast(1f)

        if (!isSwiping) {
            val dx = x - downX
            val dy = y - downY
            val directionAllowed = (dx < 0f && config.enabledLeft) || (dx > 0f && config.enabledRight)
            if (!directionAllowed || abs(dx) < config.activationThresholdPx || abs(dx) < abs(dy)) {
                return SpacebarSwipeMoveResult.NotActive
            }
            isSwiping = true
            val dir = if (dx > 0f) 1 else -1
            val activationX = downX + dir * config.activationThresholdPx
            val extraSteps = ((x - activationX) / stepPx).toInt()
            anchorX = activationX + extraSteps * stepPx
            return SpacebarSwipeMoveResult.Active(
                justActivated = true,
                cursorDelta = dir + extraSteps,
            )
        }

        val rawSteps = ((x - anchorX) / stepPx).toInt()
        if (rawSteps == 0) {
            return SpacebarSwipeMoveResult.Active(justActivated = false, cursorDelta = 0)
        }
        anchorX += rawSteps * stepPx
        val allowedSteps = when {
            rawSteps < 0 && !config.enabledLeft -> 0
            rawSteps > 0 && !config.enabledRight -> 0
            else -> rawSteps
        }
        return SpacebarSwipeMoveResult.Active(
            justActivated = false,
            cursorDelta = allowedSteps,
        )
    }

    /**
     * Finishes tracking for [pointerId].
     * Returns `true` if spacebar swipe was active and normal spacebar output should be suppressed.
     */
    fun onUp(pointerId: Long): Boolean {
        if (activePointerId != pointerId) return false
        val consumed = isSwiping
        reset()
        return consumed
    }

    fun reset() {
        activePointerId = null
        downX = 0f
        downY = 0f
        anchorX = 0f
        isSwiping = false
    }
}
