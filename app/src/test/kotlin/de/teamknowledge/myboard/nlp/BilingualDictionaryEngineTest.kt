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

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import java.io.File
import java.io.FileInputStream

class BilingualDictionaryEngineTest : FunSpec({
    val miniEngine = BilingualDictionaryEngine.fromTsvLines(
        deLines = listOf(
            "der\t216",
            "und\t213",
            "für\t193",
            "über\t190",
            "schön\t165",
            "schon\t180",
            "müssen\t147",
            "Haus\t140",
            "Straße\t137",
            "Freunde\t130",
            "vielleicht\t145",
            "wahrscheinlich\t135",
            "essen\t106",
            "Essen\t110",
            "Gift\t95",
            "schimpfwort\t80\t1",
        ),
        enLines = listOf(
            "the\t222",
            "and\t212",
            "don't\t185",
            "house\t152",
            "gift\t135",
            "because\t160",
            "friend\t140",
            "their\t175",
            "there\t180",
            "swearword\t70\t1",
        ),
    )

    test("simultaneous DE and EN exact lookup works without language switching") {
        miniEngine.isValidWord("und").shouldBeTrue()
        miniEngine.isValidWord("the").shouldBeTrue()
        miniEngine.isValidWord("Haus").shouldBeTrue()
        miniEngine.isValidWord("house").shouldBeTrue()
        miniEngine.isValidWord("The").shouldBeTrue()
        miniEngine.isValidWord("THE").shouldBeTrue()
    }

    test("German noun capitalization suggests Haus for lowercase haus while keeping valid bilingual lowercase words safe") {
        miniEngine.isValidWord("haus").shouldBeFalse()
        val hausSuggestions = miniEngine.suggest("haus")
        hausSuggestions.first().word shouldBe "Haus"
        hausSuggestions.first().isAutoCommitCandidate.shouldBeTrue()

        // 'gift' is valid lowercase English, 'essen' is valid lowercase German -> never flagged invalid
        miniEngine.isValidWord("gift").shouldBeTrue()
        miniEngine.isValidWord("essen").shouldBeTrue()
        miniEngine.suggest("gift").none { it.isAutoCommitCandidate }.shouldBeTrue()
        miniEngine.suggest("essen").none { it.isAutoCommitCandidate }.shouldBeTrue()
    }

    test("German umlaut and eszett folding works for digraphs and stripped vowels") {
        miniEngine.suggest("fuer").first().word shouldBe "für"
        miniEngine.suggest("fur").first().word shouldBe "für"
        miniEngine.suggest("ueber").first().word shouldBe "über"
        miniEngine.suggest("strasse").first().word shouldBe "Straße"
        miniEngine.suggest("mussen").first().word shouldBe "müssen"
    }

    test("ALL CAPS and TitleCase input preserves user casing style") {
        GermanFolding.applyCaseStyle("HAUS", "Haus") shouldBe "HAUS"
        GermanFolding.applyCaseStyle("FUER", "für") shouldBe "FÜR"
        GermanFolding.applyCaseStyle("The", "the") shouldBe "The"
        GermanFolding.applyCaseStyle("haus", "Haus") shouldBe "Haus"
        GermanFolding.applyCaseStyle("und", "und", sentenceStart = true) shouldBe "Und"
    }

    test("transposition and omission typos rank expected DE and EN corrections first") {
        miniEngine.suggest("teh").first().word shouldBe "the"
        miniEngine.suggest("freudne").first().word shouldBe "Freunde"
        miniEngine.suggest("vieleicht").first().word shouldBe "vielleicht"
        miniEngine.suggest("dont").first().word shouldBe "don't"
    }

    test("key proximity substitution ranks adjacent key slip cheaper than distant key on QWERTZ") {
        // On QWERTZ, 'r' is directly adjacent to 'e', whereas 'm' is far from 'e'
        val adjacentCost = KeyProximity.substitutionCost('r', 'e', KeyProximity.Layout.QWERTZ)
        val farCost = KeyProximity.substitutionCost('m', 'e', KeyProximity.Layout.QWERTZ)
        adjacentCost shouldBeLessThan farCost

        // On QWERTZ, 'z' is next to 't' and 'u'; on QWERTY, 'y' is next to 't' and 'u'
        KeyProximity.substitutionCost('z', 't', KeyProximity.Layout.QWERTZ) shouldBeLessThan
            KeyProximity.substitutionCost('y', 't', KeyProximity.Layout.QWERTZ)
        KeyProximity.substitutionCost('y', 't', KeyProximity.Layout.QWERTY) shouldBeLessThan
            KeyProximity.substitutionCost('z', 't', KeyProximity.Layout.QWERTY)
    }

    test("prefix completions appear in suggestions but are never marked auto-commit") {
        val candidates = miniEngine.suggest("wahrsc")
        candidates.map { it.word } shouldContain "wahrscheinlich"
        candidates.first { it.word == "wahrscheinlich" }.isPrefix.shouldBeTrue()
        candidates.first { it.word == "wahrscheinlich" }.isAutoCommitCandidate.shouldBeFalse()
    }

    test("possibly offensive words are filtered when allowPossiblyOffensive is false") {
        miniEngine.isValidWord("swearword", allowPossiblyOffensive = false).shouldBeFalse()
        miniEngine.isValidWord("swearword", allowPossiblyOffensive = true).shouldBeTrue()
        miniEngine.suggest("swearwor", allowPossiblyOffensive = false).map { it.word }.none { it == "swearword" }.shouldBeTrue()
        miniEngine.suggest("swearwor", allowPossiblyOffensive = true).map { it.word } shouldContain "swearword"
    }

    test("bundled gzipped DE and EN assets load cleanly and serve real bilingual lookups") {
        val deFile = File("src/main/assets/myboard/dict/de_freq.tsv.gz")
        val enFile = File("src/main/assets/myboard/dict/en_freq.tsv.gz")
        deFile.isFile.shouldBeTrue()
        enFile.isFile.shouldBeTrue()

        val fullEngine = BilingualDictionaryEngine.fromGzipTsvStreams(
            deStream = FileInputStream(deFile),
            enStream = FileInputStream(enFile),
        )
        fullEngine.size shouldBeGreaterThan 100_000
        fullEngine.isValidWord("Deutschland").shouldBeTrue()
        fullEngine.isValidWord("keyboard").shouldBeTrue()
        fullEngine.suggest("fuer").shouldNotBeEmpty()
        fullEngine.suggest("fuer").first().word shouldBe "für"
        fullEngine.suggest("teh").first().word shouldBe "the"
        fullEngine.suggest("strasse").first().word shouldBe "Straße"
        // Short 2-letter prefix scans beyond first 96 alphabetical entries to reach high-freq words like "have"/"Haus"
        fullEngine.suggest("ha", maxCandidates = 12).map { it.word } shouldContain "have"

        // Sentence-language detection prevents cross-language / rare-tail false positives mid-sentence
        val enBias = SentenceLanguageDetector.detect("this is the new ", fullEngine)
        enBias shouldBe LanguageBias.EN
        fullEngine.isProtectedValidWord("vers", enBias).shouldBeFalse()
        fullEngine.suggest("vers", languageBias = enBias).first().word shouldBe "version"
        fullEngine.isProtectedValidWord("ins", enBias).shouldBeFalse()
        fullEngine.isProtectedValidWord("gift", enBias).shouldBeTrue()

        val deBias = SentenceLanguageDetector.detect("Das ist die neue ", fullEngine)
        deBias shouldBe LanguageBias.DE
        fullEngine.isProtectedValidWord("vers", deBias).shouldBeFalse()
        val deVersSuggestions = fullEngine.suggest("vers", languageBias = deBias)
        (deVersSuggestions.first().word != "vers").shouldBeTrue()
        fullEngine.suggest("versi", languageBias = deBias).first().word shouldBe "Version"
        fullEngine.isProtectedValidWord("the", deBias).shouldBeFalse()
        fullEngine.isProtectedValidWord("gift", deBias).shouldBeFalse()

        // Following sentences preserve the previous sentence's language; empty field starts bilingual
        SentenceLanguageDetector.detect("", fullEngine) shouldBe LanguageBias.BOTH
        SentenceLanguageDetector.detect("This is the first sentence. ", fullEngine) shouldBe LanguageBias.EN
        SentenceLanguageDetector.detect("Das ist der erste Satz. ", fullEngine) shouldBe LanguageBias.DE
        SentenceLanguageDetector.detect("Das ist ein kurzer Satz.\n", fullEngine) shouldBe LanguageBias.DE
    }

    test("unseen German compounds and compound typos are reconstructed via GermanCompoundSplitter") {
        val compoundDict = BilingualDictionaryEngine.fromTsvLines(
            deLines = listOf(
                "Streit\t130",
                "Gespräch\t135",
                "Therapie\t125",
                "Platz\t155",
                "Urlaub\t138",
                "Antrag\t128",
                "Kaffee\t140",
                "Tasse\t115",
            ),
            enLines = emptyList(),
        )
        // None of these compounds exist in `compoundDict`, yet all should be reconstructed cleanly
        compoundDict.isValidWord("Streitgespräch").shouldBeFalse()
        compoundDict.suggest("Streitgesprach", languageBias = LanguageBias.DE).first().word shouldBe "Streitgespräch"
        compoundDict.suggest("Tgerapieplatz", languageBias = LanguageBias.DE).first().word shouldBe "Therapieplatz"
        compoundDict.suggest("Urlaunsantrag", languageBias = LanguageBias.DE).first().word shouldBe "Urlaubsantrag"
        compoundDict.suggest("Kaffeetassee", languageBias = LanguageBias.DE).first().word shouldBe "Kaffeetasse"
    }

    test("precompiled MBT1 binary trie fixes all reported German typos, umlaut-initial words, and compounds quickly") {
        val binFile = File("src/main/assets/myboard/dict/bilingual_dict.bin.gz")
        binFile.isFile.shouldBeTrue()

        val loadStartNs = System.nanoTime()
        val engine = FileInputStream(binFile).use { BilingualDictionaryEngine.fromBinaryStream(it) }
        val loadMs = (System.nanoTime() - loadStartNs) / 1_000_000.0
        engine.size shouldBeGreaterThan 200_000
        loadMs shouldBeLessThan 2_000.0

        // Everyday lowercase umlaut-initial words must now be valid
        for (w in listOf("üblich", "übrigens", "überhaupt", "überall", "ändern", "ähnlich", "öfter", "öffnen")) {
            engine.isValidWord(w).shouldBeTrue()
        }

        // All 9 reported real-world typo examples must rank the expected word #1
        val expectedFixes = listOf(
            "Streitgesprach" to "Streitgespräch",
            "Badehos" to "Badehose",
            "Platzchen" to "Plätzchen",
            "geszrahlt" to "gestrahlt",
            "ublivh" to "üblich",
            "Tgerapieplatz" to "Therapieplatz",
            "ubrigens" to "übrigens",
            "frklappt" to "geklappt",
            "Dankr" to "Danke",
        )
        // Warm up JIT
        for ((typed, _) in expectedFixes) {
            engine.suggest(typed, languageBias = LanguageBias.DE)
        }
        val queryStartNs = System.nanoTime()
        for ((typed, expected) in expectedFixes) {
            val candidates = engine.suggest(typed, languageBias = LanguageBias.DE)
            candidates.shouldNotBeEmpty()
            val top = candidates.first()
            top.word shouldBe expected
            println(
                "  $typed -> ${top.word} (conf=${"%.3f".format(top.confidence)}, cost=${"%.2f".format(top.editCost)}, " +
                    "auto=${top.isAutoCommitCandidate}, next=${candidates.getOrNull(1)?.let { "${it.word}:${"%.3f".format(it.confidence)}" } ?: "none"})"
            )
        }
        val avgQueryMs = (System.nanoTime() - queryStartNs) / (expectedFixes.size * 1_000_000.0)
        println("MBT1 load=${"%.1f".format(loadMs)}ms, avg hard-typo query=${"%.2f".format(avgQueryMs)}ms, entries=${engine.size}")
        avgQueryMs shouldBeLessThan 10.0

        // All 9 reported typos must pass the full Space auto-commit gate (confidence >= 0.78 & margin >= 0.10)
        val tracker = AutoCommitRevertTracker()
        for ((typed, expected) in expectedFixes) {
            val dictCands = engine.suggest(typed, languageBias = LanguageBias.DE)
            val fused = CandidateScoreFusion.fuseMidWordCandidates(
                typedWord = typed,
                dictCandidates = dictCands,
                lmLogProbs = null,
                isTypedWordValidInDict = engine.isProtectedValidWord(typed, LanguageBias.DE),
                sourceProvider = null,
                maxCandidates = 5,
            )
            val chosen = tracker.selectAutoCommitCandidate(
                typedWord = typed,
                candidates = fused,
                isTypedWordValidInDict = false,
                autoCommitEnabled = true,
                mode = AutoCommitMode.HIGH_CONFIDENCE_FIXES,
            )
            chosen?.text?.toString() shouldBe expected
        }

        // Umlaut-stripped prefix completions work (e.g. `ubrig` -> `übrigens`, `Platzch` -> `Plätzchen`)
        engine.suggest("ubrig", languageBias = LanguageBias.DE).map { it.word } shouldContain "übrigens"
        engine.suggest("Platzch", languageBias = LanguageBias.DE).map { it.word } shouldContain "Plätzchen"

        // Combined ASCII digraph + 1-key slip works (`strassw` -> `Straße`)
        engine.suggest("strassw", languageBias = LanguageBias.DE).first().word shouldBe "Straße"
    }
})
