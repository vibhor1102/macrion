/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.content.Context
import android.view.KeyEvent
import io.github.rosemoe.sora.widget.CodeEditor

/** Keep Sora's native editing commands; bridge the commands owned by our editor host. */
internal class AdvancedPythonCodeEditor(context: Context) : CodeEditor(context) {
    var intelligence: PythonEditorIntelligence? = null
    var onFind: () -> Unit = {}
    var onSave: () -> Unit = {}
    var onFindNext: (backwards: Boolean) -> Unit = {}
    var onCloseSearch: () -> Boolean = { false }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        handleShortcut(event) || super.onKeyDown(keyCode, event)

    /** Also used while the Compose search field, rather than Sora, owns focus. */
    fun handleShortcut(event: KeyEvent, searchField: Boolean = false): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || event.isAltPressed || event.isMetaPressed) return false
        when {
            event.isCtrlPressed && !event.isShiftPressed && event.keyCode == KeyEvent.KEYCODE_F ->
                if (event.repeatCount == 0) onFind()
            event.isCtrlPressed && !event.isShiftPressed && event.keyCode == KeyEvent.KEYCODE_S ->
                if (isEditable && event.repeatCount == 0) onSave()
            !searchField && event.isCtrlPressed && event.isShiftPressed && event.keyCode == KeyEvent.KEYCODE_Z ->
                if (isEditable) redo()
            !event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_F3 -> onFindNext(event.isShiftPressed)
            !event.isCtrlPressed && searchField &&
                event.keyCode in listOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER) -> onFindNext(event.isShiftPressed)
            !event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_ESCAPE -> return onCloseSearch()
            else -> return false
        }
        return true
    }

    override fun pasteText(text: CharSequence?) {
        // Sora sends paste through the IME commit path. If the clipboard starts
        // with a newline, that path adds the current line's indentation again.
        // Paste is literal source; retain normal indentation for typed Enter.
        val autoIndent = props.autoIndent
        val symbolCompletion = props.symbolPairAutoCompletion
        try {
            props.autoIndent = false
            props.symbolPairAutoCompletion = false
            super.pasteText(text)
        } finally {
            props.autoIndent = autoIndent
            props.symbolPairAutoCompletion = symbolCompletion
        }
    }
}
