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
 * Formats raw ASR transcripts for seamless insertion at the current cursor position in both
 * German and English text fields.
 */
object VoiceTextFormatter {
    private val MULTI_SPACE_REGEX = Regex("[ \\t]{2,}")
    private val NO_LEADING_SPACE_AFTER = setOf('(', '[', '{', '"', '\'', '„', '“', '«', '‹', '/', '-', '\n', '\r')
    private val LEADING_PUNCTUATION = setOf('.', ',', '!', '?', ';', ':', ')', ']', '}', '”', '»', '›')

    /**
     * Normalizes whitespace and prepends a separating space when [textBefore] ends with text
     * that requires spacing before [rawTranscript].
     */
    fun formatForInsertion(textBefore: CharSequence, rawTranscript: String): String {
        val cleaned = rawTranscript
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
        if (cleaned.isEmpty()) return ""

        val needsLeadingSpace = shouldInsertLeadingSpace(textBefore, cleaned)
        return if (needsLeadingSpace) " $cleaned" else cleaned
    }

    internal fun shouldInsertLeadingSpace(textBefore: CharSequence, cleanedTranscript: String): Boolean {
        if (textBefore.isEmpty()) return false
        val prev = textBefore[textBefore.length - 1]
        if (prev.isWhitespace() || prev in NO_LEADING_SPACE_AFTER) return false
        val first = cleanedTranscript[0]
        if (first in LEADING_PUNCTUATION) return false
        return true
    }

    /** Produces a compact single-line tail preview safe for the Smartbar dictation strip. */
    fun formatSmartbarPreview(text: String, maxChars: Int = 32): String {
        val singleLine = text.replace('\n', ' ').replace(MULTI_SPACE_REGEX, " ").trim()
        if (singleLine.length <= maxChars) return singleLine
        return "…" + singleLine.takeLast((maxChars - 1).coerceAtLeast(1)).trimStart()
    }
}
