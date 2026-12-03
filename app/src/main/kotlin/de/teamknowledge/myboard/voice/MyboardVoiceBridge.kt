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

package de.teamknowledge.myboard.voice

/**
 * Thin bridge decoupling upstream `ImeController` from Myboard's on-device voice controller.
 */
interface MyboardVoiceBridge {
    /**
     * Toggles on-device dictation when the Smartbar mic button is tapped.
     * Returns `true` if handled by Myboard Voice, or `false` to fall back to external voice IME.
     */
    fun toggleVoiceDictation(isPasswordField: Boolean, isIncognitoMode: Boolean): Boolean

    /** Stops and blocks active dictation when focus moves into a password field. */
    fun onPasswordFieldEntered()

    /** Immediately tears down audio capture and voice Smartbar on `handleFinishInputView()`. */
    fun onFinishInputView()
}
