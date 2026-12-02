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
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.k3lp.lib.text.asK3String
import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3SurroundingText
import org.k3lp.runtime.K3TextRange

class MyboardTextContextTest : FunSpec({
    fun contentOf(
        textBefore: String,
        textAfter: String = "",
        cursor: Int = textBefore.length,
    ): K3Content {
        return K3Content(
            selection = K3TextRange(cursor),
            composition = null,
            surroundingText = K3SurroundingText(
                textBefore = textBefore,
                textAfter = textAfter,
            ),
            inputContext = textBefore.asK3String(),
        )
    }

    test("middle of word followed by space replaces full word without duplicating space") {
        val content = contentOf("Ich gehe nach ha", textAfter = "us morgen")
        val parsed = MyboardTextContext.parse(content).shouldNotBeNull()
        parsed.precedingContext shouldBe "Ich gehe nach "
        parsed.wordBeforeCursor shouldBe "ha"
        parsed.wordAfterCursor shouldBe "us"
        parsed.currentWord shouldBe "haus"
        parsed.isCursorInsideWord.shouldBeTrue()
        parsed.isPostSpace.shouldBeFalse()

        val plan = MyboardTextContext.planCompletion(content, "Hause").shouldNotBeNull()
        plan.charsToDeleteBeforeCursor shouldBe 2
        plan.charsToDeleteAfterCursor shouldBe 2
        plan.textToInsert shouldBe "Hause"
        plan.newSurroundingText.textBefore shouldBe "Ich gehe nach Hause"
        plan.newSurroundingText.textAfter shouldBe " morgen"
        plan.newSelection shouldBe K3TextRange("Ich gehe nach Hause".length)
    }

    test("middle of word at end of field replaces full word and appends trailing space") {
        val content = contentOf("hello wro", textAfter = "ld")
        val parsed = MyboardTextContext.parse(content).shouldNotBeNull()
        parsed.currentWord shouldBe "wrold"
        parsed.wordBeforeCursor shouldBe "wro"
        parsed.wordAfterCursor shouldBe "ld"
        parsed.isCursorInsideWord.shouldBeTrue()

        val plan = MyboardTextContext.planCompletion(content, "world").shouldNotBeNull()
        plan.charsToDeleteBeforeCursor shouldBe 3
        plan.charsToDeleteAfterCursor shouldBe 2
        plan.textToInsert shouldBe "world "
        plan.newSurroundingText.textBefore shouldBe "hello world "
        plan.newSurroundingText.textAfter shouldBe ""
        plan.newSelection shouldBe K3TextRange("hello world ".length)
    }

    test("middle of word before punctuation replaces full word without inserting space before punctuation") {
        val content = contentOf("Ich gehe nach ha", textAfter = "sue.")
        val plan = MyboardTextContext.planCompletion(content, "Hause").shouldNotBeNull()
        plan.charsToDeleteBeforeCursor shouldBe 2
        plan.charsToDeleteAfterCursor shouldBe 3
        plan.textToInsert shouldBe "Hause"
        plan.newSurroundingText.textBefore shouldBe "Ich gehe nach Hause"
        plan.newSurroundingText.textAfter shouldBe "."
        plan.newSelection shouldBe K3TextRange("Ich gehe nach Hause".length)
    }

    test("middle of word inside quotes keeps surrounding quotes intact") {
        val content = contentOf("Say 'hel", textAfter = "o' now")
        val parsed = MyboardTextContext.parse(content).shouldNotBeNull()
        parsed.wordBeforeCursor shouldBe "hel"
        parsed.wordAfterCursor shouldBe "o"
        parsed.currentWord shouldBe "helo"
        parsed.isCursorInsideWord.shouldBeTrue()

        val plan = MyboardTextContext.planCompletion(content, "hello").shouldNotBeNull()
        plan.charsToDeleteBeforeCursor shouldBe 3
        plan.charsToDeleteAfterCursor shouldBe 1
        plan.textToInsert shouldBe "hello"
        plan.newSurroundingText.textBefore shouldBe "Say 'hello"
        plan.newSurroundingText.textAfter shouldBe "' now"
    }

    test("middle of contraction with internal apostrophe replaces entire contraction") {
        // Cursor before apostrophe: don|'t
        val beforeApostrophe = contentOf("I don", textAfter = "'t know")
        val parsed1 = MyboardTextContext.parse(beforeApostrophe).shouldNotBeNull()
        parsed1.wordBeforeCursor shouldBe "don"
        parsed1.wordAfterCursor shouldBe "'t"
        parsed1.currentWord shouldBe "don't"
        parsed1.isCursorInsideWord.shouldBeTrue()

        val plan1 = MyboardTextContext.planCompletion(beforeApostrophe, "doesn't").shouldNotBeNull()
        plan1.charsToDeleteBeforeCursor shouldBe 3
        plan1.charsToDeleteAfterCursor shouldBe 2
        plan1.textToInsert shouldBe "doesn't"
        plan1.newSurroundingText.textBefore shouldBe "I doesn't"
        plan1.newSurroundingText.textAfter shouldBe " know"

        // Cursor after apostrophe: don'|t
        val afterApostrophe = contentOf("I don'", textAfter = "t know")
        val parsed2 = MyboardTextContext.parse(afterApostrophe).shouldNotBeNull()
        parsed2.wordBeforeCursor shouldBe "don'"
        parsed2.wordAfterCursor shouldBe "t"
        parsed2.currentWord shouldBe "don't"
        parsed2.isCursorInsideWord.shouldBeTrue()

        val plan2 = MyboardTextContext.planCompletion(afterApostrophe, "didn't").shouldNotBeNull()
        plan2.charsToDeleteBeforeCursor shouldBe 4
        plan2.charsToDeleteAfterCursor shouldBe 1
        plan2.textToInsert shouldBe "didn't"
        plan2.newSurroundingText.textBefore shouldBe "I didn't"
        plan2.newSurroundingText.textAfter shouldBe " know"
    }

    test("cursor right before a word after space inserts next word without deleting following word") {
        val content = contentOf("hello ", textAfter = "world")
        val parsed = MyboardTextContext.parse(content).shouldNotBeNull()
        parsed.currentWord shouldBe ""
        parsed.wordBeforeCursor shouldBe ""
        parsed.wordAfterCursor shouldBe ""
        parsed.isCursorInsideWord.shouldBeFalse()
        parsed.isPostSpace.shouldBeTrue()

        val plan = MyboardTextContext.planCompletion(content, "my").shouldNotBeNull()
        plan.charsToDeleteBeforeCursor shouldBe 0
        plan.charsToDeleteAfterCursor shouldBe 0
        plan.textToInsert shouldBe "my "
        plan.newSurroundingText.textBefore shouldBe "hello my "
        plan.newSurroundingText.textAfter shouldBe "world"
        plan.newSelection shouldBe K3TextRange("hello my ".length)
    }

    test("cursor at start of field before a word inserts word with trailing space and keeps following word") {
        val content = contentOf("", textAfter = "world")
        val parsed = MyboardTextContext.parse(content).shouldNotBeNull()
        parsed.currentWord shouldBe ""
        parsed.isCursorInsideWord.shouldBeFalse()

        val plan = MyboardTextContext.planCompletion(content, "Hello").shouldNotBeNull()
        plan.charsToDeleteBeforeCursor shouldBe 0
        plan.charsToDeleteAfterCursor shouldBe 0
        plan.textToInsert shouldBe "Hello "
        plan.newSurroundingText.textBefore shouldBe "Hello "
        plan.newSurroundingText.textAfter shouldBe "world"
    }

    test("cursor before opening quote keeps space between inserted word and quote") {
        val content = contentOf("hello ", textAfter = "\"world\"")
        val plan = MyboardTextContext.planCompletion(content, "my").shouldNotBeNull()
        plan.charsToDeleteBeforeCursor shouldBe 0
        plan.charsToDeleteAfterCursor shouldBe 0
        plan.textToInsert shouldBe "my "
        plan.newSurroundingText.textBefore shouldBe "hello my "
        plan.newSurroundingText.textAfter shouldBe "\"world\""
    }

    test("long German compound word split by cursor is replaced completely") {
        val content = contentOf("Die Geschw", textAfter = "indigkeitsbegrenzung gilt")
        val parsed = MyboardTextContext.parse(content).shouldNotBeNull()
        parsed.currentWord shouldBe "Geschwindigkeitsbegrenzung"
        parsed.wordBeforeCursor shouldBe "Geschw"
        parsed.wordAfterCursor shouldBe "indigkeitsbegrenzung"
        parsed.isCursorInsideWord.shouldBeTrue()

        val plan = MyboardTextContext.planCompletion(content, "Geschwindigkeit").shouldNotBeNull()
        plan.charsToDeleteBeforeCursor shouldBe 6
        plan.charsToDeleteAfterCursor shouldBe 20
        plan.textToInsert shouldBe "Geschwindigkeit"
        plan.newSurroundingText.textBefore shouldBe "Die Geschwindigkeit"
        plan.newSurroundingText.textAfter shouldBe " gilt"
    }

    test("non-collapsed selection returns null") {
        val selected = K3Content(
            selection = K3TextRange(6, 11),
            composition = null,
            surroundingText = K3SurroundingText(textBefore = "hello ", textSelected = "world", textAfter = "!"),
            inputContext = "hello ".asK3String(),
        )
        MyboardTextContext.parse(selected).shouldBeNull()
        MyboardTextContext.planCompletion(selected, "there").shouldBeNull()
    }
})
