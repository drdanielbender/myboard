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

package de.teamknowledge.myboard.asr

/**
 * Bounded circular float audio buffer indexed by cumulative session sample offset so
 * [MyboardAsrEngine] can prepend real pre-roll microphone audio before Silero VAD's onset frame.
 *
 * Zeroes all retained samples immediately on [clear] to uphold privacy invariants.
 */
internal class SessionAudioHistory(
    private val capacity: Int,
) {
    private val ring = FloatArray(capacity)
    private var writePos = 0

    var totalSamples: Long = 0L
        private set

    val baseSample: Long
        get() = (totalSamples - capacity).coerceAtLeast(0L)

    fun append(samples: FloatArray) {
        if (samples.isEmpty()) return
        for (sample in samples) {
            ring[writePos] = sample
            writePos = (writePos + 1) % capacity
        }
        totalSamples += samples.size
    }

    fun slice(startSample: Long, endSample: Long): FloatArray {
        val clampedStart = maxOf(startSample, baseSample)
        val clampedEnd = minOf(endSample, totalSamples)
        val len = (clampedEnd - clampedStart).toInt()
        if (len <= 0) return FloatArray(0)

        val out = FloatArray(len)
        val retainedCount = (totalSamples - baseSample).toInt()
        val oldestPos = (writePos - retainedCount + capacity) % capacity
        val offsetFromOldest = (clampedStart - baseSample).toInt()
        var pos = (oldestPos + offsetFromOldest) % capacity
        for (i in 0 until len) {
            out[i] = ring[pos]
            pos++
            if (pos == capacity) pos = 0
        }
        return out
    }

    fun clear() {
        ring.fill(0f)
        writePos = 0
        totalSamples = 0L
    }
}
