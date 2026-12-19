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

package de.teamknowledge.myboard.settings

import dev.patrickgold.jetpref.datastore.annotations.Preferences
import dev.patrickgold.jetpref.datastore.jetprefDataStoreOf
import dev.patrickgold.jetpref.datastore.model.PreferenceModel

val MyboardAiPreferenceStore = jetprefDataStoreOf(MyboardAiPreferenceModel::class)

@Preferences
abstract class MyboardAiPreferenceModel : PreferenceModel() {
    companion object {
        const val NAME = "myboard-ai-prefs"
    }

    val enabled = boolean(
        key = "myboard_ai__enabled",
        default = true,
    )

    val activeModelFileName = string(
        key = "myboard_ai__active_model_file_name",
        default = "",
    )

    val autoCommitEnabled = boolean(
        key = "myboard_ai__auto_commit_enabled",
        default = true,
    )

    /** When true (and autoCommitEnabled is true), auto-accepts the top predicted word/completion on Space. */
    val autoAcceptMostLikelyWord = boolean(
        key = "myboard_ai__auto_accept_most_likely_word",
        default = false,
    )

    /** Opt-in local learning of personal words (from `keep` taps and repeated typing outside private fields). */
    val personalLearningEnabled = boolean(
        key = "myboard_ai__personal_learning_enabled",
        default = false,
    )

    /** Remembers whether the user unfolded the Smartbar shared quick-action icons. */
    val smartbarActionsUserUnfolded = boolean(
        key = "myboard_ai__smartbar_actions_user_unfolded",
        default = false,
    )

    /** Defaults to 2 big cores to avoid big.LITTLE stalls; configurable 1..6. */
    val threads = int(
        key = "myboard_ai__threads",
        default = 2,
    )

    /** Unload model after 60 s idle to keep 4 GB devices lean. */
    val idleUnloadSeconds = int(
        key = "myboard_ai__idle_unload_seconds",
        default = 60,
    )

    /** E Ink-safe debounce delay before calling `:ml` (default 105 ms). */
    val debounceMs = int(
        key = "myboard_ai__debounce_ms",
        default = 105,
    )

    /** Context window in tokens (default 256, keeps KV cache < 10-15 MB). */
    val contextTokens = int(
        key = "myboard_ai__context_tokens",
        default = 256,
    )

    // --- Feature 2: On-Device Voice Transcription (ASR) ---

    val voiceEnabled = boolean(
        key = "myboard_voice__enabled",
        default = true,
    )

    val activeAsrModelId = string(
        key = "myboard_voice__active_model_id",
        default = "",
    )

    /** Controls `:ml` RAM sharing between LLM and ASR: "auto" | "exclusive" | "co_resident". */
    val mlResidencyPolicy = string(
        key = "myboard_ml__residency_policy",
        default = "auto",
    )

    /** Defaults to 2 big cores to avoid big.LITTLE stalls; configurable 1..6. */
    val voiceThreads = int(
        key = "myboard_voice__threads",
        default = 2,
    )

    /** Unload ASR model after 30 s idle to keep 4 GB devices lean. */
    val voiceIdleUnloadSeconds = int(
        key = "myboard_voice__idle_unload_seconds",
        default = 30,
    )

    /** Auto-stop recording after N seconds of continuous silence (0 = Off). */
    val voiceAutoStopSilenceSeconds = int(
        key = "myboard_voice__auto_stop_silence_seconds",
        default = 8,
    )

    /** Silero VAD minimum silence duration in ms to commit an utterance segment. */
    val voiceVadMinSilenceMs = int(
        key = "myboard_voice__vad_min_silence_ms",
        default = 350,
    )

    /** Optional language hint ("auto" | "de" | "en") for Whisper/SenseVoice models. */
    val voiceLanguageHint = string(
        key = "myboard_voice__language_hint",
        default = "auto",
    )
}
