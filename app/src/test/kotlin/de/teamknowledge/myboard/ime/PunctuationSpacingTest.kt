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

import android.text.InputType
import de.teamknowledge.myboard.nlp.MyboardTextContext
import dev.patrickgold.florisboard.ime.editor.InputAttributes
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.k3lp.lib.text.K3String
import org.k3lp.lib.text.asK3String
import org.k3lp.model.K3Model
import org.k3lp.model.layer.K3LayerId
import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3Editor
import org.k3lp.runtime.K3InputMethod
import org.k3lp.runtime.K3InputMethodState
import org.k3lp.runtime.K3SurroundingText
import org.k3lp.runtime.K3TextRange

class PunctuationSpacingTest : FunSpec({
    for (mark in listOf(".", ",", "?", "!", ";", ":")) {
        test("typing $mark after a word replaces the full run of ordinary spaces") {
            val input = punctuationInput(before = "\tGrüße   ", after = " rest")

            input.emitText(mark.asK3String())

            input.state.editor.text shouldBe "\tGrüße$mark rest"
            input.state.content.selection shouldBe K3TextRange(7)
        }
    }

    test("punctuation follows an accepted completion and consecutive marks stay together") {
        val content = punctuationInput("hel").state.content
        val completion = checkNotNull(MyboardTextContext.planCompletion(content, "hello"))
        completion.newSurroundingText.textBefore shouldBe "hello "
        val input = punctuationInput(completion.newSurroundingText.textBefore)

        input.emitText("?".asK3String())
        input.emitText("!".asK3String())

        input.state.editor.text shouldBe "hello?!"
    }

    test("a typed mark closes a gap after punctuation already attached to a word") {
        val input = punctuationInput("hello?   ")

        input.emitText("!".asK3String())

        input.state.editor.text shouldBe "hello?!"
    }

    test("punctuation preserves indentation across a line break") {
        val input = punctuationInput("word\n    ")

        input.emitText("!".asK3String())

        input.state.editor.text shouldBe "word\n    !"
    }

    test("punctuation replaces a selection without changing the preceding spaces") {
        val input = punctuationInput(before = "word  ", selected = "here", after = " later")

        input.emitText(",".asK3String())

        input.state.editor.text shouldBe "word  , later"
    }

    test("leading indentation, tabs, nonbreaking spaces and standalone symbols are preserved") {
        for (before in listOf("    ", "word\t  ", "word\u00A0  ", "?  ")) {
            val input = punctuationInput(before)
            input.emitText("!".asK3String())
            input.state.editor.text shouldBe "$before!"
        }
    }

    test("other symbols and text are emitted with ordinary spacing") {
        for (value in listOf("-", "…", "!next")) {
            val input = punctuationInput("word  ")
            input.emitText(value.asK3String())
            input.state.editor.text shouldBe "word  $value"
        }
    }

    test("typed punctuation attaches to a decomposed word without changing its accents") {
        val word = "Cafe\u0301"
        val input = punctuationInput("$word  ")

        input.emitText(".".asK3String())

        input.state.editor.text shouldBe "$word."
    }

    test("private and unsuitable editors are skipped before reading live text") {
        val content = punctuationInput("word  ").state.content
        PunctuationSpacing.plan(content, "!", proseAttributes, isPrivate = true) {
            error("Read from a private editor")
        } shouldBe null

        for (type in listOf(
            InputType.TYPE_NULL,
            InputType.TYPE_CLASS_NUMBER,
            InputType.TYPE_CLASS_PHONE,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
        )) {
            PunctuationSpacing.plan(content, "!", InputAttributes.wrap(type), isPrivate = false) {
                error("Read from an unsuitable editor")
            } shouldBe null
        }
    }

    test("spacing edit requires a matching live suffix and collapsed cursor") {
        val content = punctuationInput("word  ").state.content
        PunctuationSpacing.plan(content, "!", proseAttributes, isPrivate = false) { null } shouldBe null
        PunctuationSpacing.plan(content, "!", proseAttributes, isPrivate = false) {
            EditorTextSnapshot(K3SurroundingText(textBefore = "d x"), content.selection, it)
        } shouldBe null
        PunctuationSpacing.plan(content, "!", proseAttributes, isPrivate = false) {
            EditorTextSnapshot(K3SurroundingText(textBefore = "d  ", textSelected = "x"), K3TextRange(6, 7), it)
        } shouldBe null
    }

    for ((description, liveSelection) in listOf(
        "unknown selection" to null,
        "a different collapsed cursor" to K3TextRange(13),
    )) {
        test("matching live suffix does not allow a spacing edit with $description") {
            val content = punctuationInput(before = "word  ", after = " word  ").state.content

            PunctuationSpacing.plan(content, "!", proseAttributes, isPrivate = false) { charsBefore ->
                EditorTextSnapshot(K3SurroundingText(textBefore = "d  "), liveSelection, charsBefore)
            } shouldBe null
        }
    }
})

private val proseAttributes = InputAttributes.wrap(InputType.TYPE_CLASS_TEXT)

private fun punctuationInput(before: String, selected: String = "", after: String = ""): PunctuationInput {
    val content = K3Content(
        selection = K3TextRange(before.length, before.length + selected.length),
        composition = null,
        surroundingText = K3SurroundingText(textBefore = before, textSelected = selected, textAfter = after),
        inputContext = before.asK3String(),
    )
    val editor = PunctuationEditor(before + selected + after, content.selection)
    return PunctuationInput(PunctuationState(K3Model.Empty, editor, content, K3LayerId.BASE))
}

private class PunctuationInput(state: PunctuationState) :
    K3InputMethod.UpdateStateScope<PunctuationState, PunctuationEditor>(state) {
    override fun emitText(value: K3String) {
        val editor = state.editor
        val edit = PunctuationSpacing.plan(
            content = state.content,
            typedText = value.toText(),
            attributes = proseAttributes,
            isPrivate = false,
            readEditor = editor::snapshot,
        )
        if (edit == null) {
            super.emitText(value)
            return
        }
        val cursor = state.content.selection.min
        editor.replaceText(
            range = (cursor - edit.charsToDeleteBeforeCursor) until cursor,
            text = edit.textToInsert,
            newSelection = edit.newSelection,
            newComposition = null,
        )
        resetContent(edit.newSelection, edit.newSurroundingText)
    }
}

private class PunctuationState(
    model: K3Model,
    editor: PunctuationEditor,
    content: K3Content,
    touchLayerId: K3LayerId,
) : K3InputMethodState<PunctuationState, PunctuationEditor>(model, editor, content, touchLayerId) {
    override fun copy(model: K3Model, editor: PunctuationEditor, content: K3Content, touchLayerId: K3LayerId) =
        PunctuationState(model, editor, content, touchLayerId)
}

private class PunctuationEditor(var text: String, private var selection: K3TextRange) : K3Editor {
    override fun replaceText(range: IntRange, text: String, newSelection: K3TextRange, newComposition: K3TextRange?) {
        this.text = this.text.replaceRange(range.first, range.last + 1, text)
        selection = newSelection
    }

    override fun setComposition(newComposition: K3TextRange?) = Unit

    fun snapshot(charsBefore: Int) = EditorTextSnapshot(
        surroundingText = K3SurroundingText(
            textBefore = text.substring((selection.min - charsBefore).coerceAtLeast(0), selection.min),
            textSelected = text.substring(selection.min, selection.max),
        ),
        selection = selection,
        requestedBeforeChars = charsBefore,
    )
}
