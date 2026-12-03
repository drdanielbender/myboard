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

package de.teamknowledge.myboard.nlp

import dev.patrickgold.florisboard.ime.editor.FlorisEditorInfo
import dev.patrickgold.florisboard.ime.editor.InputAttributes
import dev.patrickgold.florisboard.ime.keyboard3.ImeState
import dev.patrickgold.florisboard.ime.keyboard3.ImeStateFlags
import dev.patrickgold.florisboard.ime.text.key.KeyVariation

/**
 * Central privacy/sensitivity gate enforcing Myboard's mandatory invariants:
 * whenever password, sensitive variation, or incognito mode is active, suggestions must be
 * suppressed and in-memory ML KV-cache state must be cleared immediately.
 */
object MyboardPrivacyGate {
    fun isPrivateOrSensitive(state: ImeState): Boolean {
        return isPrivateOrSensitive(state.flags, state.editor.info)
    }

    fun isPrivateOrSensitive(
        flags: ImeStateFlags,
        info: FlorisEditorInfo,
    ): Boolean {
        return isPrivateOrSensitive(
            isIncognitoMode = flags.isIncognitoMode,
            keyVariation = flags.keyVariation,
            inputVariation = info.inputAttributes.variation,
            flagNoPersonalizedLearning = info.imeOptions.flagNoPersonalizedLearning,
        )
    }

    fun isPrivateOrSensitive(
        isIncognitoMode: Boolean,
        keyVariation: KeyVariation,
        inputVariation: InputAttributes.Variation,
        flagNoPersonalizedLearning: Boolean = false,
    ): Boolean {
        if (isIncognitoMode) return true
        if (keyVariation == KeyVariation.PASSWORD) return true
        if (flagNoPersonalizedLearning) return true
        return isPasswordField(keyVariation, inputVariation)
    }

    fun isPasswordField(
        keyVariation: KeyVariation,
        inputVariation: InputAttributes.Variation,
    ): Boolean {
        if (keyVariation == KeyVariation.PASSWORD) return true
        return when (inputVariation) {
            InputAttributes.Variation.PASSWORD,
            InputAttributes.Variation.VISIBLE_PASSWORD,
            InputAttributes.Variation.WEB_PASSWORD,
                -> true
            else -> false
        }
    }
}
