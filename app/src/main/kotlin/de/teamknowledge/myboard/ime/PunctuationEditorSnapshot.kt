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

import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import dev.patrickgold.florisboard.ime.keyboard3.ImeEditor
import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3SurroundingText
import org.k3lp.runtime.K3TextRange

internal fun ImeEditor.planPunctuationSpacing(content: K3Content, typedText: String, isPrivate: Boolean) =
    PunctuationSpacing.plan(
        content = content,
        typedText = typedText,
        attributes = info.inputAttributes,
        isPrivate = isPrivate,
        readExtracted = this::readPunctuationExtractedSnapshot,
        readEditor = { getSurroundingTextSnapshot(it, 0, allowSeparateReads = false) },
    )

private fun ImeEditor.readPunctuationExtractedSnapshot(charsBefore: Int): EditorTextSnapshot? {
    if (charsBefore !in 1..PunctuationExtractedSnapshot.MAX_CHARS) return null
    val connection = ic.get() ?: return null
    val request = ExtractedTextRequest().apply {
        hintMaxChars = PunctuationExtractedSnapshot.MAX_CHARS
    }
    val extracted = try {
        connection.getExtractedText(request, 0)
    } catch (_: RuntimeException) {
        null
    } ?: return null
    if (extracted.flags and ExtractedText.FLAG_SELECTING != 0) return null

    return PunctuationExtractedSnapshot.fromWindow(
        text = extracted.text ?: return null,
        startOffset = extracted.startOffset,
        selectionStart = extracted.selectionStart,
        selectionEnd = extracted.selectionEnd,
        partialStartOffset = extracted.partialStartOffset,
        charsBefore = charsBefore,
    )
}

internal object PunctuationExtractedSnapshot {
    const val MAX_CHARS = 2048

    fun fromWindow(
        text: CharSequence,
        startOffset: Int,
        selectionStart: Int,
        selectionEnd: Int,
        partialStartOffset: Int,
        charsBefore: Int,
    ): EditorTextSnapshot? {
        if (partialStartOffset != -1 || text.length > MAX_CHARS || charsBefore !in 1..MAX_CHARS) return null
        if (selectionStart != selectionEnd || selectionStart !in charsBefore..text.length) return null
        if (startOffset !in 0..(Int.MAX_VALUE - selectionStart)) return null

        return EditorTextSnapshot(
            surroundingText = K3SurroundingText(
                textBefore = text.subSequence(selectionStart - charsBefore, selectionStart).toString(),
            ),
            selection = K3TextRange(startOffset + selectionStart),
            requestedBeforeChars = charsBefore,
        )
    }
}
