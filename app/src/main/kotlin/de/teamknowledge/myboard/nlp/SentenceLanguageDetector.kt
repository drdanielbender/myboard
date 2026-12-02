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

import java.util.Locale

enum class LanguageBias {
    DE,
    EN,
    BOTH,
}

/**
 * Lightweight detector that infers whether the current text field is predominantly German or
 * English using the bundled DE/EN frequency dictionary.
 *
 * Persists across sentence boundaries (`.`, `!`, `?`, `\n`) so following sentences stay in the
 * same language, and resets to bilingual (`BOTH`) naturally when starting in an empty text field.
 */
object SentenceLanguageDetector {
    private const val MIN_MARGIN = 45
    private const val MAX_WORDS_TO_INSPECT = 20

    fun detect(
        precedingContext: String,
        dictionary: BilingualDictionaryEngine?,
    ): LanguageBias {
        if (dictionary == null || precedingContext.isBlank()) return LanguageBias.BOTH

        val words = extractWords(precedingContext)
        if (words.isEmpty()) return LanguageBias.BOTH

        var deScore = 0
        var enScore = 0
        val start = (words.size - MAX_WORDS_TO_INSPECT).coerceAtLeast(0)
        for (i in start until words.size) {
            val rawWord = words[i]
            val lower = rawWord.lowercase(Locale.ROOT)
            // Strong orthographic cue: German umlauts/eszett
            if (lower.any { it == 'ä' || it == 'ö' || it == 'ü' || it == 'ß' }) {
                deScore += 140
            }
            val (deFreq, enFreq) = dictionary.getLanguageFrequencies(rawWord)
            val diff = deFreq - enFreq
            when {
                diff >= 20 -> deScore += diff
                diff <= -20 -> enScore += -diff
            }
        }

        return when {
            enScore >= deScore + MIN_MARGIN -> LanguageBias.EN
            deScore >= enScore + MIN_MARGIN -> LanguageBias.DE
            else -> LanguageBias.BOTH
        }
    }

    private fun extractWords(text: String): List<String> {
        val result = ArrayList<String>(16)
        var i = 0
        val n = text.length
        while (i < n) {
            while (i < n && !text[i].isLetter()) i++
            val start = i
            while (i < n && (text[i].isLetter() || text[i] == '\'' || text[i] == '\u2019')) i++
            if (i > start) {
                val token = text.substring(start, i).trimEnd('\'', '\u2019')
                if (token.isNotEmpty()) result.add(token)
            }
        }
        return result
    }
}
