/*
 * Copyright (C) 2026 The FlorisBoard Contributors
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

package dev.patrickgold.florisboard.ime.keyboard3

import android.content.ClipDescription
import android.content.ContentUris
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import de.teamknowledge.myboard.ime.EditorTextSnapshot
import de.teamknowledge.myboard.ime.MinimalTextEdit
import de.teamknowledge.myboard.ime.MinimalTextEditPlanner
import dev.patrickgold.florisboard.FlorisApplication
import dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardFileStorage
import dev.patrickgold.florisboard.ime.clipboard.provider.ClipboardItem
import dev.patrickgold.florisboard.ime.editor.FlorisEditorInfo
import dev.patrickgold.florisboard.ime.editor.ImeOptions
import org.k3lp.runtime.K3Content
import org.k3lp.runtime.K3Editor
import org.k3lp.runtime.K3SurroundingText
import org.k3lp.runtime.K3TextRange
import java.lang.ref.WeakReference
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

open class ImeEditor(
    val ic: WeakReference<InputConnection>,
    val info: FlorisEditorInfo,
) : K3Editor {
    // MYBOARD-TEMP: Track pre-edit K3Content so replaceText can emit minimal InputConnection edits
    // until upstream k3lp provides insertAtSelection() / deleteAroundSelection().
    @PublishedApi
    internal var previousContentForEdit: K3Content? = null

    inline fun withPreviousContent(content: K3Content, block: () -> Unit) {
        previousContentForEdit = content
        try {
            block()
        } finally {
            previousContentForEdit = null
        }
    }

    fun getSurroundingText(charsBefore: Int, charsAfter: Int): K3SurroundingText {
        val ic = ic.get() ?: return K3SurroundingText.Empty
        // TODO maybe use eet for getSurroundingText??
//        val eet = ic.getExtractedText(
//            ExtractedTextRequest().apply {
//                token = -1
//                flags = 0
//                hintMaxLines = 10
//                hintMaxChars = 10000
//            },
//            0,
//        )
//        eet.
        val textBeforeCursor = ic.getTextBeforeCursor(charsBefore, 0) ?: return K3SurroundingText.Empty
        val textAfterCursor = ic.getTextAfterCursor(charsAfter, 0) ?: return K3SurroundingText.Empty
        val textSelected = ic.getSelectedText(0) ?: ""
        //val surroundingText = TextUtils.concat(textBeforeCursor, textSelected, textAfterCursor)
        return K3SurroundingText(
            textBefore = textBeforeCursor.toString(),
            textSelected = textSelected.toString(),
            textAfter = textAfterCursor.toString(),
        )
    }

    // MYBOARD-TEMP: Snapshot live surrounding text + exact selection (API 31+) to detect and
    // reconcile backspace desyncs on inline-autocomplete editors (e.g. Firefox URL bar).
    fun getSurroundingTextSnapshot(
        charsBefore: Int,
        charsAfter: Int,
        allowSeparateReads: Boolean = true,
    ): EditorTextSnapshot? {
        val ic = ic.get() ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val st = try {
                ic.getSurroundingText(charsBefore, charsAfter, 0)
            } catch (_: RuntimeException) {
                null
            }
            if (st != null) {
                val text = st.text
                val minSel = minOf(st.selectionStart, st.selectionEnd).coerceIn(0, text.length)
                val maxSel = maxOf(st.selectionStart, st.selectionEnd).coerceIn(0, text.length)
                val surrounding = K3SurroundingText(
                    textBefore = text.subSequence(0, minSel).toString(),
                    textSelected = text.subSequence(minSel, maxSel).toString(),
                    textAfter = text.subSequence(maxSel, text.length).toString(),
                )
                val selection = if (
                    st.offset >= 0 &&
                    st.selectionStart in 0..text.length &&
                    st.selectionEnd in 0..text.length
                ) {
                    K3TextRange(
                        start = st.offset + st.selectionStart,
                        end = st.offset + st.selectionEnd,
                    )
                } else {
                    null
                }
                return EditorTextSnapshot(
                    surroundingText = surrounding,
                    selection = selection,
                    requestedBeforeChars = charsBefore,
                )
            }
        }
        if (!allowSeparateReads) return null
        val textBeforeCursor = try {
            ic.getTextBeforeCursor(charsBefore, 0)
        } catch (_: RuntimeException) {
            null
        } ?: return null
        val textAfterCursor = try {
            ic.getTextAfterCursor(charsAfter, 0)
        } catch (_: RuntimeException) {
            null
        } ?: return null
        val textSelected = try {
            ic.getSelectedText(0)
        } catch (_: RuntimeException) {
            null
        } ?: ""
        return EditorTextSnapshot(
            surroundingText = K3SurroundingText(
                textBefore = textBeforeCursor.toString(),
                textSelected = textSelected.toString(),
                textAfter = textAfterCursor.toString(),
            ),
            selection = null,
            requestedBeforeChars = charsBefore,
        )
    }

    // TODO this function is very heavy => we need to optimize k3lp to provide:
    //  insertAtSelection() (for simple appends)
    //  deleteAroundSelection() for bksp/fw delete
    //  in some cases replaceText() is needed due to the transform rules, but we abuse it waaaay too much
    override fun replaceText(
        range: IntRange,
        text: String,
        newSelection: K3TextRange,
        newComposition: K3TextRange?,
    ) {
        val ic = ic.get() ?: return
        // MYBOARD-TEMP: Apply minimal InputConnection diff to avoid full-prefix rewrites
        // stretching SPAN_EXCLUSIVE_EXCLUSIVE ReplacementSpan/ImageSpan emoji spans.
        val edit = MinimalTextEditPlanner.plan(
            previousContent = previousContentForEdit,
            range = range,
            text = text,
            newSelection = newSelection,
        )
        ic.beginBatchEdit()
        try {
            when (edit) {
                is MinimalTextEdit.InsertAtCursor -> {
                    ic.finishComposingText()
                    ic.commitText(edit.text, 1)
                }
                is MinimalTextEdit.DeleteBeforeCursor -> {
                    ic.finishComposingText()
                    ic.deleteSurroundingText(edit.charsBefore, 0)
                }
                is MinimalTextEdit.ReplaceRange -> {
                    ic.setComposingRegion(edit.start, edit.endExclusive)
                    ic.commitText(edit.text, 1)
                    ic.setSelection(newSelection.start, newSelection.end)
                }
                is MinimalTextEdit.NoOp -> {
                    if (edit.updateSelection) {
                        ic.setSelection(newSelection.start, newSelection.end)
                    }
                }
            }
            setComposition(newComposition)
        } finally {
            ic.endBatchEdit()
        }
    }

    fun deleteSurroundingText(charsBefore: Int, charsAfter: Int) {
        val ic = ic.get() ?: return
        ic.deleteSurroundingText(charsBefore, charsAfter)
    }

    // MYBOARD-TEMP: Atomic replacement around cursor for suggestion completions, space auto-commit,
    // and 1-step backspace revert until upstream keyboard3 implements emitCompletion natively.
    fun replaceAroundCursor(charsBefore: Int, charsAfter: Int, replacement: String) {
        val ic = ic.get() ?: return
        ic.beginBatchEdit()
        try {
            ic.finishComposingText()
            if (charsBefore > 0 || charsAfter > 0) {
                ic.deleteSurroundingText(charsBefore, charsAfter)
            }
            if (replacement.isNotEmpty()) {
                ic.commitText(replacement, 1)
            }
        } finally {
            ic.endBatchEdit()
        }
    }

    fun replaceBeforeCursor(charsBefore: Int, replacement: String) {
        replaceAroundCursor(charsBefore = charsBefore, charsAfter = 0, replacement = replacement)
    }

    fun performClipboardCopy(): Boolean {
        val ic = ic.get() ?: return false
        return ic.performContextMenuAction(android.R.id.copy)
    }

    fun performClipboardCut(): Boolean {
        val ic = ic.get() ?: return false
        return ic.performContextMenuAction(android.R.id.cut)
    }

    fun performClipboardPaste(): Boolean {
        val ic = ic.get() ?: return false
        return ic.performContextMenuAction(android.R.id.paste)
    }

    fun performClipboardPasteMedia(item: ClipboardItem): Boolean {
        val ic = ic.get() ?: return false
        val uri = item.uri ?: return false
        val mimeTypes = item.mimeTypes
        val id = ContentUris.parseId(uri)
        val appContext = FlorisApplication.getHack() // TODO this is a hack
        val file = ClipboardFileStorage.getFileForId(appContext, id)
        if (!file.exists()) return false
        val inputContentInfo = InputContentInfoCompat(
            uri,
            ClipDescription("clipboard media file", mimeTypes.toTypedArray()),
            null,
        )
        ic.finishComposingText()
        val flags = InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION
        return InputConnectionCompat.commitContent(ic, info.base, inputContentInfo, flags, null)
    }

    fun performSelectAll(): Boolean {
        val ic = ic.get() ?: return false
        ic.finishComposingText()
        return if (info.isRawInputEditor) {
            sendDownUpKeyEvent(KeyEvent.KEYCODE_A, meta(ctrl = true))
        } else {
            ic.performContextMenuAction(android.R.id.selectAll)
        }
    }

    fun performTextShare(): Boolean {
        val selectedText = getSurroundingText(0, 0).textSelected

        if (selectedText.isEmpty()) return false

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, selectedText)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val chooser = Intent.createChooser(intent, null).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        return try {
            val appContext = FlorisApplication.getHack()  // TODO this is a hack
            appContext.startActivity(chooser)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun performUndo(): Boolean {
        return sendDownUpKeyEvent(KeyEvent.KEYCODE_Z, meta(ctrl = true))
    }

    fun performRedo(): Boolean {
        return sendDownUpKeyEvent(KeyEvent.KEYCODE_Z, meta(ctrl = true, shift = true))
    }

    fun performEditorAction(action: ImeOptions.Action) {
        val ic = ic.get() ?: return
        ic.performEditorAction(action.toInt())
    }

    private fun meta(
        ctrl: Boolean = false,
        alt: Boolean = false,
        shift: Boolean = false,
    ): Int {
        var metaState = 0
        if (ctrl) {
            metaState = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        }
        if (alt) {
            metaState = metaState or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        }
        if (shift) {
            metaState = metaState or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        }
        return metaState
    }

    private fun InputConnection.sendDownKeyEvent(keyCode: Int, metaState: Int, downTime: Long) {
        sendKeyEvent(
            KeyEvent(
                downTime, downTime,
                KeyEvent.ACTION_DOWN, keyCode, 0, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE
            )
        )
    }

    private fun InputConnection.sendUpKeyEvent(keyCode: Int, metaState: Int, downTime: Long, upTime: Long) {
        sendKeyEvent(
            KeyEvent(
                downTime, upTime,
                KeyEvent.ACTION_UP, keyCode, 0, metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE
            )
        )
    }

    fun sendDownUpKeyEvent(keyCode: Int, metaState: Int = 0): Boolean {
        val ic = ic.get() ?: return false
        val downTime = SystemClock.uptimeMillis()
        ic.sendDownKeyEvent(keyCode, metaState, downTime)
        val upTime = SystemClock.uptimeMillis()
        ic.sendUpKeyEvent(keyCode, metaState, downTime, upTime)
        return true
    }

    override fun setComposition(newComposition: K3TextRange?) {
        val ic = ic.get() ?: return
        if (newComposition == null || newComposition.isCollapsed()) {
            ic.finishComposingText()
        } else {
            ic.setComposingRegion(newComposition.start, newComposition.end)
        }
    }

    private inline fun InputConnection.batchEdit(block: () -> Unit) {
        contract {
            callsInPlace(block, InvocationKind.EXACTLY_ONCE)
        }
        requestCursorUpdates(0)
        beginBatchEdit()
        block()
        endBatchEdit()
        requestCursorUpdates(CURSOR_UPDATES)
    }

    companion object {
        /**
         * The input connection update cursor flags.
         *
         * MUST NOT contain filter flags, as these behave strangely with some editors!!
         */
        const val CURSOR_UPDATES = InputConnection.CURSOR_UPDATE_MONITOR or InputConnection.CURSOR_UPDATE_IMMEDIATE

        val Disconnected = ImeEditor(
            ic = WeakReference(null),
            info = FlorisEditorInfo.Unspecified,
        )
    }
}
