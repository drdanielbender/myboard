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

/**
 * Policy governing Smartbar shared quick-action row expansion vs word suggestions.
 *
 * Rules:
 * - When the user has collapsed the Smartbar (`userUnfolded == false`), it ALWAYS stays
 *   collapsed (`false`) — appearing or disappearing word suggestions never unfold the icons.
 * - When the user has unfolded the Smartbar (`userUnfolded == true`), it displays word
 *   suggestions (`false`) while suggestions are present (and no text is selected), and
 *   switches back to Smartbar icons (`true`) only when there are currently no suggestions
 *   shown (or text is selected).
 */
object SmartbarSwitchPolicy {
    fun shouldShowSharedActions(
        userUnfolded: Boolean,
        hasSuggestions: Boolean,
        hasSelection: Boolean,
    ): Boolean {
        if (!userUnfolded) return false
        return !hasSuggestions || hasSelection
    }
}
