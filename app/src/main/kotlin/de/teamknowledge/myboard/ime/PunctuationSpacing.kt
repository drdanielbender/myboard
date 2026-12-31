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

package de.teamknowledge.myboard.ime

import de.teamknowledge.myboard.nlp.MyboardTextContext
import dev.patrickgold.florisboard.ime.editor.InputAttributes
import org.k3lp.runtime.K3Content

internal object PunctuationSpacing {
    private const val MARKS = ".,?!;:"

    fun plan(
        content: K3Content,
        typedText: String,
        attributes: InputAttributes,
        isPrivate: Boolean,
        readExtracted: ((charsBefore: Int) -> EditorTextSnapshot?)? = null,
        readEditor: (charsBefore: Int) -> EditorTextSnapshot?,
    ): MyboardTextContext.TextReplacePlan? {
        if (typedText.isEmpty() || typedText.any { it !in MARKS }) return null
        if (isPrivate || !isProseEditor(attributes) || content.selection.isNotCollapsed()) return null
        val before = content.surroundingText.textBefore
        if (!before.endsWith(' ') || before.length > content.selection.min) return null

        val spacesStart = before.indexOfLast { it != ' ' } + 1
        var wordEnd = spacesStart
        while (wordEnd > 0 && before[wordEnd - 1] in MARKS) wordEnd--
        val lastWordCharacter = lastWordCharacterStart(before, wordEnd) ?: return null

        // Confirm the suffix and cursor against the editor before deleting from cached context.
        val suffix = before.substring(lastWordCharacter)
        val surrounding = readEditor(suffix.length)
        if (surrounding?.surroundingText?.textSelected?.isNotEmpty() == true) return null
        val snapshot = surrounding?.takeIf { it.selection != null }
            ?: readExtracted?.invoke(suffix.length)
            ?: return null
        if (!snapshot.surroundingText.textBefore.endsWith(suffix) ||
            snapshot.surroundingText.textSelected.isNotEmpty() ||
            snapshot.selection != content.selection
        ) return null

        return MyboardTextContext.planReplaceBeforeCursor(content, before.length - spacesStart, typedText)
    }

    private fun lastWordCharacterStart(text: String, end: Int): Int? {
        var index = end
        while (index > 0) {
            val codePoint = text.codePointBefore(index)
            index -= Character.charCount(codePoint)
            if (Character.isLetterOrDigit(codePoint)) return index
            when (Character.getType(codePoint)) {
                Character.NON_SPACING_MARK.toInt(),
                Character.COMBINING_SPACING_MARK.toInt(),
                Character.ENCLOSING_MARK.toInt(),
                    -> continue
                else -> return null
            }
        }
        return null
    }

    private fun isProseEditor(attributes: InputAttributes): Boolean {
        if (attributes.type != InputAttributes.Type.TEXT || attributes.flagTextAutoComplete) return false
        return when (attributes.variation) {
            InputAttributes.Variation.LONG_MESSAGE,
            InputAttributes.Variation.SHORT_MESSAGE,
                -> true
            InputAttributes.Variation.NORMAL,
            InputAttributes.Variation.EMAIL_SUBJECT,
            InputAttributes.Variation.WEB_EDIT_TEXT,
                -> !attributes.flagTextNoSuggestions
            else -> false
        }
    }
}
