/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.app.Application
import android.content.ClipData
import android.graphics.Canvas
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.widget.SymbolPairMatch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedPythonKeyboardTest {
    private fun withEditor(block: (AdvancedPythonCodeEditor) -> Unit) {
        val editor = AdvancedPythonCodeEditor(RuntimeEnvironment.getApplication())
        try { editor.setTabWidth(4); block(editor) } finally { editor.release() }
    }

    private fun loadSource(editor: AdvancedPythonCodeEditor, source: CharSequence) {
        editor.setText(source)
        // Sora measures a new document on its executor, then enables input on
        // the main looper. Model that lifecycle instead of typing into a busy view.
        val deadline = System.nanoTime() + 5_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (editor.isEditable) break
            Thread.sleep(1)
        } while (System.nanoTime() < deadline)
        assertTrue("Sora did not finish preparing its document", editor.isEditable)
        // Native selection/cursor commands measure rendered rows. Give them the
        // same initialized viewport they have in the on-screen AndroidView.
        editor.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        editor.layout(0, 0, 800, 600)
        editor.draw(Canvas())
    }

    private fun press(editor: AdvancedPythonCodeEditor, key: Int, modifiers: Int = 0, repeat: Int = 0): Boolean {
        // Sora tracks Shift from modifier key events, as delivered by a real
        // hardware keyboard; attaching META_SHIFT_ON only to Tab is insufficient.
        val modifierKeys = buildList {
            if (modifiers and KeyEvent.META_CTRL_ON != 0) add(KeyEvent.KEYCODE_CTRL_LEFT)
            if (modifiers and KeyEvent.META_SHIFT_ON != 0) add(KeyEvent.KEYCODE_SHIFT_LEFT)
        }
        modifierKeys.forEach { editor.onKeyDown(it, KeyEvent(KeyEvent.ACTION_DOWN, it)) }
        val handled = editor.onKeyDown(key, KeyEvent(0, 0, KeyEvent.ACTION_DOWN, key, repeat, modifiers))
        editor.onKeyUp(key, KeyEvent(0, 0, KeyEvent.ACTION_UP, key, 0, modifiers))
        modifierKeys.asReversed().forEach { editor.onKeyUp(it, KeyEvent(KeyEvent.ACTION_UP, it)) }
        return handled
    }

    @Test fun `hardware find and save reach the host without changing source or repeating saves`() = withEditor { editor ->
        val source = "def main():\n    pass\n"
        loadSource(editor, source)
        var finds = 0
        var saves = 0
        editor.onFind = { finds++ }
        editor.onSave = { saves++ }
        assertTrue(press(editor, KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON))
        assertTrue(press(editor, KeyEvent.KEYCODE_S, KeyEvent.META_CTRL_ON))
        assertTrue(press(editor, KeyEvent.KEYCODE_S, KeyEvent.META_CTRL_ON, repeat = 1))
        editor.isEditable = false
        assertTrue(press(editor, KeyEvent.KEYCODE_S, KeyEvent.META_CTRL_ON))
        assertTrue(press(editor, KeyEvent.KEYCODE_F, KeyEvent.META_CTRL_ON))
        assertEquals(2, finds)
        assertEquals(1, saves)
        assertEquals(source, editor.text.toString())
    }

    @Test fun `Ctrl Shift Z redoes while ordinary Ctrl Z still undoes`() = withEditor { editor ->
        loadSource(editor, "before")
        editor.setSelection(0, 6)
        editor.commitText(" after")
        press(editor, KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON)
        assertEquals("before", editor.text.toString())
        assertTrue(press(editor, KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON))
        assertEquals("before after", editor.text.toString())
        press(editor, KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON)
        press(editor, KeyEvent.KEYCODE_Y, KeyEvent.META_CTRL_ON)
        assertEquals("before after", editor.text.toString())
    }

    @Test fun `search navigation handles both directions and escape leaves source untouched`() = withEditor { editor ->
        loadSource(editor, "one\none\n")
        val directions = mutableListOf<Boolean>()
        var searchOpen = true
        editor.onFindNext = { directions += it }
        editor.onCloseSearch = { searchOpen.also { searchOpen = false } }
        assertTrue(press(editor, KeyEvent.KEYCODE_F3))
        assertTrue(press(editor, KeyEvent.KEYCODE_F3, KeyEvent.META_SHIFT_ON))
        assertTrue(editor.handleShortcut(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER), searchField = true))
        assertTrue(editor.handleShortcut(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0,
            KeyEvent.META_SHIFT_ON), searchField = true))
        assertEquals(listOf(false, true, false, true), directions)
        assertTrue(press(editor, KeyEvent.KEYCODE_ESCAPE))
        assertFalse(searchOpen)
        assertFalse(editor.handleShortcut(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ESCAPE)))
        assertFalse(editor.handleShortcut(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_F3)))
        assertFalse(editor.handleShortcut(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Z, 0,
            KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON), searchField = true))
        assertEquals("one\none\n", editor.text.toString())
    }

    @Test fun `clipboard paste beginning with a newline preserves Python indentation and is one undo`() = withEditor { editor ->
        val source = "def main():\n    pass\n"
        val clipboard = "\n    print('你好')\n    if ready:\n        click()"
        loadSource(editor, source)
        editor.setSelection(1, 4)
        val insertion = editor.cursor.left
        editor.clipboardManager.setPrimaryClip(ClipData.newPlainText("Python", clipboard))
        press(editor, KeyEvent.KEYCODE_V, KeyEvent.META_CTRL_ON)
        val expected = source.substring(0, insertion) + clipboard + source.substring(insertion)
        assertEquals(expected, editor.text.toString())
        assertTrue(editor.props.autoIndent)
        editor.undo()
        assertEquals(source, editor.text.toString())
        editor.redo()
        assertEquals(expected, editor.text.toString())
    }

    @Test fun `replacing a large script and recreating the editor retains one-step undo`() {
        val old = "def old():\n    pass\n"
        val replacement = buildString {
            append("# pasted complete script\r\n")
            repeat(1000) { append("def action_$it():\r\n    print('step $it')\r\n\r\n") }
        }
        lateinit var content: Content
        withEditor { editor ->
            loadSource(editor, old)
            editor.selectAll()
            editor.clipboardManager.setPrimaryClip(ClipData.newPlainText("Python", replacement))
            press(editor, KeyEvent.KEYCODE_V, KeyEvent.META_CTRL_ON)
            assertEquals(replacement, editor.text.toString())
            content = editor.text
        }
        withEditor { recreated ->
            loadSource(recreated, content)
            press(recreated, KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON)
            assertEquals(old, recreated.text.toString())
            press(recreated, KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)
            assertEquals(replacement, recreated.text.toString())
        }
    }

    @Test fun `paste restores auto indentation for ordinary typed Enter`() = withEditor { editor ->
        loadSource(editor, "    first")
        editor.setSelection(0, 9)
        editor.pasteText("\n    second")
        assertEquals("    first\n    second", editor.text.toString())
        press(editor, KeyEvent.KEYCODE_ENTER)
        assertEquals("    first\n    second\n    ", editor.text.toString())
    }

    @Test fun `pasted opening brackets stay literal while typed brackets still complete`() = withEditor { editor ->
        editor.props.overrideSymbolPairs.putPair('(', SymbolPairMatch.SymbolPair("(", ")"))
        editor.props.overrideSymbolPairs.putPair('[', SymbolPairMatch.SymbolPair("[", "]"))
        loadSource(editor, "value = ")
        editor.setSelection(0, 8)
        editor.pasteText("(")
        assertEquals("value = (", editor.text.toString())
        assertTrue(editor.props.symbolPairAutoCompletion)
        editor.commitText("[")
        assertEquals("value = ([]", editor.text.toString())
    }

    @Test fun `Tab and Shift Tab retain native selected-block indentation`() = withEditor { editor ->
        val source = "if ready:\n    first()\n    second()"
        loadSource(editor, source)
        editor.setSelectionRegion(1, 0, 2, 12)
        press(editor, KeyEvent.KEYCODE_TAB)
        assertEquals("if ready:\n        first()\n        second()", editor.text.toString())
        press(editor, KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON)
        assertEquals(source, editor.text.toString())
    }

    @Test fun `switching Python files keeps independent undo histories and cursor positions in one editor`() = withEditor { editor ->
        val state = AdvancedPythonEditorState()
        state.bind(editor, "program.py", "main = 1")
        loadSource(editor, editor.text)
        editor.setSelection(0, 8)
        editor.commitText("0")
        val main = editor.text.toString()
        val mainCursor = editor.cursor.left
        state.select("army.py")
        state.bind(editor, "army.py", "army = 2")
        loadSource(editor, editor.text)
        editor.setSelection(0, 8)
        editor.commitText("0")
        val helper = editor.text.toString()
        state.select("program.py")
        state.bind(editor, "program.py", main)
        loadSource(editor, editor.text)
        assertSame(editor, state.view)
        assertEquals(mainCursor, editor.cursor.left)
        editor.undo()
        assertEquals("main = 1", editor.text.toString())
        assertEquals(helper, state.stateFor("army.py").content.toString())
        state.select("army.py")
        state.bind(editor, "army.py", helper)
        loadSource(editor, editor.text)
        editor.undo()
        assertEquals("army = 2", editor.text.toString())
    }

    @Test fun `renaming preserves editing state while deleting returns to the entry point`() = withEditor { editor ->
        val state = AdvancedPythonEditorState()
        state.select("army.py")
        state.bind(editor, "army.py", "army = 1")
        loadSource(editor, editor.text)
        editor.setSelection(0, 5)
        val before = state.file
        state.renamed("army.py", "helpers/army.py")
        assertSame(before, state.file)
        state.bind(editor, "helpers/army.py", "army = 1")
        assertEquals(5, editor.cursor.left)
        state.deleted("helpers/army.py")
        assertEquals("program.py", state.path)
        state.bind(editor, "program.py", "main = 1")
        assertEquals("main = 1", editor.text.toString())
        assertNotSame(before, state.file)
    }
}
