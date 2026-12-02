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

/**
 * German/English orthography folding utilities for bilingual lookup and case preservation.
 *
 * Supports:
 * - Digraph expansion/folding (`ä`/`ö`/`ü`/`ß` <-> `ae`/`oe`/`ue`/`ss`)
 * - Umlaut/diacritic stripping (`ä`->`a`, `ö`->`o`, `ü`->`u`, `ß`->`s`)
 * - Case-style preservation (ALL CAPS, TitleCase, German noun capitalization)
 */
object GermanFolding {
    /**
     * Lowercases [word] and expands German umlauts/eszett into ASCII digraphs
     * (`ä` -> `ae`, `ö` -> `oe`, `ü` -> `ue`, `ß` -> `ss`).
     */
    fun foldToAsciiDigraph(word: String): String {
        val lower = word.lowercase(Locale.ROOT)
        var needsWork = false
        for (ch in lower) {
            if (ch == 'ä' || ch == 'ö' || ch == 'ü' || ch == 'ß') {
                needsWork = true
                break
            }
        }
        if (!needsWork) return lower
        val sb = StringBuilder(lower.length + 4)
        for (ch in lower) {
            when (ch) {
                'ä' -> sb.append("ae")
                'ö' -> sb.append("oe")
                'ü' -> sb.append("ue")
                'ß' -> sb.append("ss")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Lowercases [word] and maps German umlauts/eszett and common Latin accents to base ASCII letters
     * (`ä` -> `a`, `ö` -> `o`, `ü` -> `u`, `ß` -> `s`, `é`/`è`/`ê` -> `e`, etc.).
     */
    fun stripUmlauts(word: String): String {
        val lower = word.lowercase(Locale.ROOT)
        var needsWork = false
        for (ch in lower) {
            if (ch > '\u007f') {
                needsWork = true
                break
            }
        }
        if (!needsWork) return lower
        val sb = StringBuilder(lower.length)
        for (ch in lower) {
            sb.append(
                when (ch) {
                    'ä', 'á', 'à', 'â', 'ã', 'å' -> 'a'
                    'ö', 'ó', 'ò', 'ô', 'õ' -> 'o'
                    'ü', 'ú', 'ù', 'û' -> 'u'
                    'ß' -> 's'
                    'é', 'è', 'ê', 'ë' -> 'e'
                    'í', 'ì', 'î', 'ï' -> 'i'
                    'ñ' -> 'n'
                    'ç' -> 'c'
                    'ý', 'ÿ' -> 'y'
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    /**
     * True if [typed] and [candidate] differ only in umlauts/eszett or ASCII digraph equivalents
     * (e.g., `fuer` <-> `für`, `fur` <-> `für`, `strasse` <-> `Straße`, `mussen` <-> `müssen`).
     */
    fun isUmlautOrEszettEquivalent(typed: String, candidate: String): Boolean {
        val tLower = typed.lowercase(Locale.ROOT)
        val cLower = candidate.lowercase(Locale.ROOT)
        if (tLower == cLower) return false
        return foldToAsciiDigraph(tLower) == foldToAsciiDigraph(cLower) ||
            stripUmlauts(tLower) == stripUmlauts(cLower)
    }

    /**
     * True if [typed] and [candidate] differ solely by letter casing (e.g., `haus` <-> `Haus`).
     */
    fun isCaseOnlyDifference(typed: String, candidate: String): Boolean {
        return typed != candidate && typed.equals(candidate, ignoreCase = true)
    }

    /**
     * Applies the user's typing case style onto a dictionary [canonical] word while preserving
     * canonical German noun capitalization (e.g., typing `haus` with canonical `Haus` yields `Haus`).
     */
    fun applyCaseStyle(
        typed: String,
        canonical: String,
        sentenceStart: Boolean = false,
    ): String {
        if (canonical.isEmpty()) return canonical
        val hasLetters = typed.any { it.isLetter() }
        if (typed.length >= 2 && hasLetters && typed.all { !it.isLetter() || it.isUpperCase() }) {
            return canonical.uppercase(Locale.GERMAN)
        }
        val shouldCapitalizeFirst = sentenceStart || (typed.isNotEmpty() && typed[0].isUpperCase())
        if (shouldCapitalizeFirst && canonical[0].isLowerCase()) {
            return canonical[0].uppercaseChar() + canonical.substring(1)
        }
        return canonical
    }
}
