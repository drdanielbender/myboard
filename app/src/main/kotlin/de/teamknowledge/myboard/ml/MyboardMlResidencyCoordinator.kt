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

import android.app.ActivityManager
import android.content.Context
import de.teamknowledge.myboard.asr.AsrServiceStatus
import de.teamknowledge.myboard.asr.MyboardAsrBackend
import de.teamknowledge.myboard.llm.MlServiceStatus
import de.teamknowledge.myboard.llm.MyboardLlmBackend

/**
 * Controls how `:ml` shares RAM between `llama.cpp` (word prediction) and `sherpa-onnx` (ASR).
 */
enum class MlResidencyPolicy(val prefValue: String, val label: String) {
    /** Mutually exclusive on <=6 GB RAM devices, co-resident on >6 GB RAM devices. */
    AUTO("auto", "Auto (RAM-adaptive)"),
    /** Always unload the inactive model before loading the other. */
    EXCLUSIVE("exclusive", "Always mutually exclusive (lowest RAM)"),
    /** Allow LLM and ASR to remain loaded simultaneously until their idle timeouts. */
    CO_RESIDENT("co_resident", "Keep both loaded"),
    ;

    companion object {
        fun fromPref(value: String?): MlResidencyPolicy =
            entries.firstOrNull { it.prefValue == value } ?: AUTO
    }
}

/**
 * Coordinates `:ml` RAM residency across [MyboardLlmBackend] and [MyboardAsrBackend] without
 * coupling `:lib:myboard-llm` to `:lib:myboard-asr`.
 */
class MyboardMlResidencyCoordinator(
    private val llmBackend: MyboardLlmBackend,
    private val asrBackend: MyboardAsrBackend,
    private val totalRamBytes: Long,
    private val policyProvider: () -> MlResidencyPolicy,
    private val isVoiceSessionActive: () -> Boolean = { false },
    private val onDiagnostic: ((level: Char, tag: String, message: String) -> Unit)? = null,
) {
    fun isMutualExclusionActive(): Boolean =
        shouldEnforceMutualExclusion(policyProvider(), totalRamBytes)

    /**
     * Called right before loading the ASR model in `:ml`. Unloads the LLM first on RAM-constrained
     * devices so ONNX Runtime allocates cleanly without triggering Android's LMK.
     */
    fun prepareForAsrLoad() {
        if (!isMutualExclusionActive()) return
        val llmStatus = llmBackend.statusFlow.value
        if (llmStatus == MlServiceStatus.READY || llmStatus == MlServiceStatus.LOADING) {
            onDiagnostic?.invoke('I', "ML", "residency unloading LLM ($llmStatus) before ASR load")
            llmBackend.unloadModel()
        }
    }

    /**
     * Called right before loading the LLM model in `:ml`. Returns `false` if a voice recording
     * session is currently active and mutual exclusion forbids evicting ASR mid-dictation.
     */
    fun prepareForLlmLoad(): Boolean {
        if (!isMutualExclusionActive()) return true
        if (isVoiceSessionActive()) {
            return false
        }
        val asrStatus = asrBackend.statusFlow.value
        if (asrStatus == AsrServiceStatus.READY || asrStatus == AsrServiceStatus.LOADING) {
            onDiagnostic?.invoke('I', "ML", "residency unloading ASR ($asrStatus) before LLM load")
            asrBackend.unloadModel()
        }
        return true
    }

    companion object {
        /** Devices with <=6 GiB total RAM enforce mutual exclusion in AUTO mode. */
        const val CO_RESIDENT_RAM_THRESHOLD_BYTES: Long = 6L * 1024L * 1024L * 1024L

        fun shouldEnforceMutualExclusion(
            policy: MlResidencyPolicy,
            totalRamBytes: Long,
        ): Boolean = when (policy) {
            MlResidencyPolicy.EXCLUSIVE -> true
            MlResidencyPolicy.CO_RESIDENT -> false
            MlResidencyPolicy.AUTO -> totalRamBytes <= CO_RESIDENT_RAM_THRESHOLD_BYTES
        }

        fun detectTotalRamBytes(context: Context): Long {
            return try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                    ?: return 4L * 1024L * 1024L * 1024L
                val info = ActivityManager.MemoryInfo()
                am.getMemoryInfo(info)
                info.totalMem.takeIf { it > 0L } ?: (4L * 1024L * 1024L * 1024L)
            } catch (_: Throwable) {
                4L * 1024L * 1024L * 1024L
            }
        }
    }
}

/**
 * Delegating [MyboardLlmBackend] wrapper that checks [MyboardMlResidencyCoordinator.prepareForLlmLoad]
 * before warming up or loading the LLM in `:ml`, keeping `MyboardTransformerSuggestionProvider`
 * decoupled from ASR residency logic.
 */
class CoordinatedLlmBackend(
    private val delegate: MyboardLlmBackend,
    private val coordinatorProvider: () -> MyboardMlResidencyCoordinator?,
) : MyboardLlmBackend by delegate {
    override suspend fun ensureModelLoaded(
        modelPath: String,
        nCtx: Int,
        nThreads: Int,
        useMmap: Boolean,
    ): Boolean {
        if (coordinatorProvider()?.prepareForLlmLoad() == false) {
            return false
        }
        return delegate.ensureModelLoaded(modelPath, nCtx, nThreads, useMmap)
    }

    override fun triggerLazyWarmup(
        modelPath: String,
        nCtx: Int,
        nThreads: Int,
    ) {
        if (coordinatorProvider()?.prepareForLlmLoad() == false) {
            return
        }
        delegate.triggerLazyWarmup(modelPath, nCtx, nThreads)
    }
}
