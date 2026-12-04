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

/**
 * Pipeline stages emitted while integrating a locally downloaded model into private app storage.
 */
enum class ModelImportStage {
    /** Opening the source URI and inspecting file/archive metadata. */
    PREPARING,
    /** Extracting an archive or copying model bytes into private storage. */
    TRANSFERRING,
    /** Verifying model structure, headers, and required components. */
    VALIDATING,
    /** Committing the validated bundle into private storage and activating it. */
    FINALIZING,
}

/**
 * Snapshot of live model-integration progress for UI visualization.
 */
data class ModelImportProgress(
    val stage: ModelImportStage,
    val sourceName: String,
    val bytesProcessed: Long = 0L,
    val totalBytes: Long = -1L,
    val secondaryBytes: Long = 0L,
    val currentItemName: String? = null,
    val itemsProcessed: Int = 0,
    val totalItems: Int = 0,
) {
    /** Determinate progress fraction in `[0f, 1f]`, or `null` if total size is unknown. */
    val fraction: Float?
        get() = if (totalBytes > 0L) {
            (bytesProcessed.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            null
        }
}
