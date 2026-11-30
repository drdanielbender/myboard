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

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class SpacebarSwipeHandlerTest : FunSpec({
    val defaultConfig = SpacebarSwipeConfig.fromThresholdPx(
        thresholdPx = 32f, // activation = 16f, step = 8f
        enabledLeft = true,
        enabledRight = true,
    )

    test("tap without exceeding threshold does not activate and does not consume up") {
        val handler = SpacebarSwipeHandler(defaultConfig)
        handler.onDown(pointerId = 1L, x = 100f, y = 50f, isSpaceKey = true)
        handler.onMove(pointerId = 1L, x = 110f, y = 52f) shouldBe SpacebarSwipeMoveResult.NotActive
        handler.onUp(pointerId = 1L) shouldBe false
    }

    test("non-space key never activates swipe") {
        val handler = SpacebarSwipeHandler(defaultConfig)
        handler.onDown(pointerId = 1L, x = 100f, y = 50f, isSpaceKey = false)
        handler.onMove(pointerId = 1L, x = 200f, y = 50f) shouldBe SpacebarSwipeMoveResult.NotActive
        handler.onUp(pointerId = 1L) shouldBe false
    }

    test("vertical swipe does not activate horizontal cursor swipe") {
        val handler = SpacebarSwipeHandler(defaultConfig)
        handler.onDown(pointerId = 1L, x = 100f, y = 50f, isSpaceKey = true)
        handler.onMove(pointerId = 1L, x = 120f, y = 90f) shouldBe SpacebarSwipeMoveResult.NotActive
        handler.onUp(pointerId = 1L) shouldBe false
    }

    test("horizontal swipe right activates and steps smoothly then suppresses space on up") {
        val handler = SpacebarSwipeHandler(defaultConfig)
        handler.onDown(pointerId = 1L, x = 100f, y = 50f, isSpaceKey = true)

        // Crossing activation threshold (16f) emits 1 step right
        handler.onMove(pointerId = 1L, x = 116f, y = 50f) shouldBe SpacebarSwipeMoveResult.Active(
            justActivated = true,
            cursorDelta = 1,
        )
        // Moving less than 1 step (8f) stays active with 0 delta
        handler.onMove(pointerId = 1L, x = 120f, y = 50f) shouldBe SpacebarSwipeMoveResult.Active(
            justActivated = false,
            cursorDelta = 0,
        )
        // Crossing next step boundary (124f) emits +1
        handler.onMove(pointerId = 1L, x = 125f, y = 50f) shouldBe SpacebarSwipeMoveResult.Active(
            justActivated = false,
            cursorDelta = 1,
        )
        // Reversing direction smoothly steps left
        handler.onMove(pointerId = 1L, x = 108f, y = 50f) shouldBe SpacebarSwipeMoveResult.Active(
            justActivated = false,
            cursorDelta = -2,
        )

        handler.onUp(pointerId = 1L) shouldBe true
        // Subsequent tap after swipe resets cleanly
        handler.onDown(pointerId = 2L, x = 100f, y = 50f, isSpaceKey = true)
        handler.onUp(pointerId = 2L) shouldBe false
    }

    test("fast single-frame swipe left emits activation plus extra steps") {
        val handler = SpacebarSwipeHandler(defaultConfig)
        handler.onDown(pointerId = 1L, x = 100f, y = 50f, isSpaceKey = true)
        // dx = -32f -> activation at -16f (-1) + 2 extra 8f steps (-2) = -3
        handler.onMove(pointerId = 1L, x = 68f, y = 50f) shouldBe SpacebarSwipeMoveResult.Active(
            justActivated = true,
            cursorDelta = -3,
        )
        handler.onUp(pointerId = 1L) shouldBe true
    }

    test("respects disabled direction configuration") {
        val leftOnly = SpacebarSwipeConfig.fromThresholdPx(
            thresholdPx = 32f,
            enabledLeft = true,
            enabledRight = false,
        )
        val handler = SpacebarSwipeHandler(leftOnly)
        handler.onDown(pointerId = 1L, x = 100f, y = 50f, isSpaceKey = true)

        // Swiping right does not activate
        handler.onMove(pointerId = 1L, x = 140f, y = 50f) shouldBe SpacebarSwipeMoveResult.NotActive
        // Swiping left activates
        handler.onMove(pointerId = 1L, x = 84f, y = 50f) shouldBe SpacebarSwipeMoveResult.Active(
            justActivated = true,
            cursorDelta = -1,
        )
        // Reversing right while active does not emit right steps
        handler.onMove(pointerId = 1L, x = 100f, y = 50f) shouldBe SpacebarSwipeMoveResult.Active(
            justActivated = false,
            cursorDelta = 0,
        )
        handler.onUp(pointerId = 1L) shouldBe true
    }
})
