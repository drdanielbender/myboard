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

package de.teamknowledge.myboard.ml

import de.teamknowledge.myboard.asr.AsrModelMetadata
import de.teamknowledge.myboard.asr.AsrServiceStatus
import de.teamknowledge.myboard.asr.MyboardAsrBackend
import de.teamknowledge.myboard.asr.MyboardAsrEventListener
import de.teamknowledge.myboard.llm.MlServiceStatus
import de.teamknowledge.myboard.llm.ModelMetadata
import de.teamknowledge.myboard.llm.MyboardLlmBackend
import de.teamknowledge.myboard.llm.NextWordPrediction
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.jupiter.api.Test

class MyboardMlResidencyCoordinatorTest {
    private class FakeLlmBackend(initialStatus: MlServiceStatus) : MyboardLlmBackend {
        val status = MutableStateFlow(initialStatus)
        override val statusFlow: StateFlow<MlServiceStatus> = status
        override val modelInfoFlow: StateFlow<ModelMetadata> = MutableStateFlow(ModelMetadata.Unloaded)
        var unloadCalls = 0
        override fun isReady(): Boolean = status.value == MlServiceStatus.READY
        override suspend fun ensureModelLoaded(modelPath: String, nCtx: Int, nThreads: Int, useMmap: Boolean) = true
        override suspend fun predictNextWords(contextUtf8: String, maxWords: Int, maxSubwordsPerWord: Int) = emptyList<NextWordPrediction>()
        override suspend fun predictPrefixWords(contextBeforeWordUtf8: String, prefixUtf8: String, maxWords: Int, maxSubwordsPerWord: Int) = emptyList<NextWordPrediction>()
        override suspend fun scoreCandidates(contextBeforeWordUtf8: String, candidates: List<String>) = null
        override fun clearKvCache() {}
        override fun notifyIdle(unloadDelayMs: Long) {}
        override fun cancelIdleUnload() {}
        override fun unloadModel() {
            unloadCalls++
            status.value = MlServiceStatus.IDLE_UNLOADED
        }
    }

    private class FakeAsrBackend(initialStatus: AsrServiceStatus) : MyboardAsrBackend {
        val status = MutableStateFlow(initialStatus)
        override val statusFlow: StateFlow<AsrServiceStatus> = status
        override val modelInfoFlow: StateFlow<AsrModelMetadata> = MutableStateFlow(AsrModelMetadata.Unloaded)
        var unloadCalls = 0
        override fun isReady(): Boolean = status.value == AsrServiceStatus.READY
        override fun setEventListener(listener: MyboardAsrEventListener?) {}
        override suspend fun ensureModelLoaded(
            bundleDir: String,
            numThreads: Int,
            vadThreshold: Float,
            vadMinSilenceSec: Float,
            vadMaxSpeechSec: Float,
            languageHint: String,
        ) = true
        override suspend fun startSession(clearPrevious: Boolean) = true
        override fun acceptAudioPcm16(samples: ShortArray) = true
        override fun finishSession() {}
        override fun cancelSession() {}
        override fun notifyIdle(unloadDelayMs: Long) {}
        override fun cancelIdleUnload() {}
        override fun unloadModel() {
            unloadCalls++
            status.value = AsrServiceStatus.IDLE_UNLOADED
        }
    }

    @Test
    fun `AUTO mode enforces mutual exclusion on 4 GB baseline device`() {
        val llm = FakeLlmBackend(MlServiceStatus.READY)
        val asr = FakeAsrBackend(AsrServiceStatus.IDLE_UNLOADED)
        var voiceActive = false
        val coordinator = MyboardMlResidencyCoordinator(
            llmBackend = llm,
            asrBackend = asr,
            totalRamBytes = 4L * 1024 * 1024 * 1024,
            policyProvider = { MlResidencyPolicy.AUTO },
            isVoiceSessionActive = { voiceActive },
        )

        coordinator.isMutualExclusionActive().shouldBeTrue()
        coordinator.prepareForAsrLoad()
        llm.unloadCalls shouldBe 1

        asr.status.value = AsrServiceStatus.READY
        voiceActive = true
        coordinator.prepareForLlmLoad().shouldBeFalse()
        asr.unloadCalls shouldBe 0

        voiceActive = false
        coordinator.prepareForLlmLoad().shouldBeTrue()
        asr.unloadCalls shouldBe 1
    }

    @Test
    fun `AUTO mode allows co-residency on 12 GB device`() {
        val llm = FakeLlmBackend(MlServiceStatus.READY)
        val asr = FakeAsrBackend(AsrServiceStatus.READY)
        val coordinator = MyboardMlResidencyCoordinator(
            llmBackend = llm,
            asrBackend = asr,
            totalRamBytes = 12L * 1024 * 1024 * 1024,
            policyProvider = { MlResidencyPolicy.AUTO },
        )

        coordinator.isMutualExclusionActive().shouldBeFalse()
        coordinator.prepareForAsrLoad()
        coordinator.prepareForLlmLoad().shouldBeTrue()
        llm.unloadCalls shouldBe 0
        asr.unloadCalls shouldBe 0
    }

    @Test
    fun `explicit policy overrides device RAM heuristic`() {
        MyboardMlResidencyCoordinator.shouldEnforceMutualExclusion(
            MlResidencyPolicy.EXCLUSIVE,
            12L * 1024 * 1024 * 1024,
        ).shouldBeTrue()
        MyboardMlResidencyCoordinator.shouldEnforceMutualExclusion(
            MlResidencyPolicy.CO_RESIDENT,
            4L * 1024 * 1024 * 1024,
        ).shouldBeFalse()
    }
}
