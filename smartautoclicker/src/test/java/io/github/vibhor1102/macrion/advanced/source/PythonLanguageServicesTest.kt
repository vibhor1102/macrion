/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.app.Application
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticRegion
import io.github.rosemoe.sora.lang.styling.Span
import io.github.rosemoe.sora.lang.styling.TextStyle
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PythonLanguageServicesTest {
    private fun position(line: Int, column: Int) = JSONObject().put("line", line).put("character", column)
    private fun range(line: Int, start: Int, end: Int) = JSONObject().put("start", position(line, start)).put("end", position(line, end))

    private fun withEditor(source: String, block: (AdvancedPythonCodeEditor) -> Unit) {
        val editor = AdvancedPythonCodeEditor(RuntimeEnvironment.getApplication())
        try {
            editor.setText(source)
            val deadline = System.nanoTime() + 5_000_000_000L
            do {
                shadowOf(Looper.getMainLooper()).idle()
                if (editor.isEditable) break
                Thread.sleep(1)
            } while (System.nanoTime() < deadline)
            assertTrue(editor.isEditable)
            editor.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
            editor.layout(0, 0, 800, 600)
            editor.draw(Canvas())
            block(editor)
        } finally { editor.release() }
    }

    @Test fun `completion replaces the server range and adds its import in one undo`() {
        val source = "# 😀\nresult = datac"
        val item = JSONObject().put("label", "dataclass").put("kind", 3)
            .put("textEdit", JSONObject().put("range", range(1, 9, 14)).put("newText", "dataclass"))
            .put("additionalTextEdits", JSONArray().put(JSONObject().put("range", range(0, 0, 0))
                .put("newText", "from dataclasses import dataclass\n")))
        withEditor(source) { editor ->
            editor.setSelection(1, 14)
            PythonLanguageCompletion(source, item, 1, 14, AdvancedPythonApi("")).performCompletion(editor, editor.text, 1, 14)
            assertEquals("from dataclasses import dataclass\n# 😀\nresult = dataclass()", editor.text.toString())
            assertEquals(editor.text.length - 1, editor.cursor.left)
            editor.undo()
            assertEquals(source, editor.text.toString())
        }
    }

    @Test fun `completion respects insert-replace ranges without duplicating existing parentheses`() {
        val source = "value.uppOLD()"
        val item = JSONObject().put("label", "upper").put("kind", 2)
            .put("textEdit", JSONObject().put("insert", range(0, 6, 9)).put("replace", range(0, 6, 12)).put("newText", "upper"))
        withEditor(source) { editor ->
            editor.setSelection(0, 9)
            PythonLanguageCompletion(source, item, 0, 9, AdvancedPythonApi("")).performCompletion(editor, editor.text, 0, 9)
            assertEquals("value.upper()", editor.text.toString())
        }
    }

    @Test fun `a stale completion cannot change a newer document`() {
        val item = JSONObject().put("label", "upper").put("kind", 2)
        withEditor("newer text") { editor ->
            PythonLanguageCompletion("value.up", item, 0, 8, AdvancedPythonApi("")).performCompletion(editor, editor.text, 0, 8)
            assertEquals("newer text", editor.text.toString())
        }
    }

    @Test fun `a completion from another file cannot change identical source text`() {
        val source = "value.up"
        val item = JSONObject().put("label", "upper").put("kind", 2)
        withEditor(source) { editor ->
            val completion = PythonLanguageCompletion(source, item, 0, 8, AdvancedPythonApi(""), isCurrent = { false })
            completion.performCompletion(editor, editor.text, 0, 8)
            assertEquals(source, editor.text.toString())
        }
    }

    @Test fun `malformed completion ranges cannot partially edit or crash the editor`() {
        val source = "value.up"
        val item = JSONObject().put("label", "upper").put("kind", 2)
            .put("textEdit", JSONObject().put("range", range(0, 6, 100)).put("newText", "upper"))
        withEditor(source) { editor ->
            PythonLanguageCompletion(source, item, 0, 8, AdvancedPythonApi("")).performCompletion(editor, editor.text, 0, 8)
            assertEquals(source, editor.text.toString())
        }
    }

    @Test fun `resource completion replaces the whole key once and preserves surrounding Python`() {
        val source = "picture.find('Stale', similarity=0.8)"
        val kind = PythonResourceKind("imageTargets", "id", "image", "Image")
        val argument = PythonResourceCursor(kind, "Sta", source.indexOf("Stale"), source.indexOf("Stale") + 6, '\'')
        withEditor(source) { editor ->
            PythonResourceCompletion(source, argument, PythonResource("imageTargets", "image_1", "Start battle"))
                .performCompletion(editor, editor.text, 0, source.indexOf("Stale") + 3)
            assertEquals("picture.find('image_1', similarity=0.8)", editor.text.toString())
            editor.undo()
            assertEquals(source, editor.text.toString())
        }
    }

    @Test fun `stale unresolved and cross-file resource completions cannot edit Python`() {
        val source = "picture.find('Sta"
        val kind = PythonResourceKind("imageTargets", "id", "image", "Image")
        val argument = PythonResourceCursor(kind, "Sta", source.length - 3, source.length, '\'')
        val resource = PythonResource("imageTargets", "image_1", "Start battle")
        withEditor(source) { editor ->
            PythonResourceCompletion(source, argument, resource) { false }.performCompletion(editor, editor.text, 0, source.length)
            assertEquals(source, editor.text.toString())
            PythonResourceCompletion(source, argument.copy(definitionOffset = 10), resource).performCompletion(editor, editor.text, 0, source.length)
            assertEquals(source, editor.text.toString())
        }
        withEditor("newer text") { editor ->
            PythonResourceCompletion(source, argument, resource).performCompletion(editor, editor.text, 0, source.length)
            assertEquals("newer text", editor.text.toString())
        }
    }

    @Test fun `diagnostic locations preserve UTF16 positions and display native detail messages`() {
        val source = "# 😀\ncount: int = 'bad'"
        val item = JSONObject().put("range", range(1, 13, 18)).put("severity", 1).put("message", "Expected int")
        val diagnostics = pythonDiagnostics(source, JSONArray().put(item))
        val regions = mutableListOf<DiagnosticRegion>()
        diagnostics.queryInRegion(regions, 0, source.length)
        assertEquals(1, regions.size)
        assertEquals(source.indexOf("'bad'"), regions.single().startIndex)
        assertEquals(DiagnosticRegion.SEVERITY_ERROR, regions.single().severity)
        assertEquals("Expected int", regions.single().detail.briefMessage)
        assertEquals(source.indexOf("count"), pythonOffset(source, position(1, 0)))
    }

    @Test fun `semantic colors preserve lexical boundaries and no-completion flags`() {
        val semantic = PythonSemanticStyles()
        semantic.update(JSONArray(listOf(0, 2, 3, 0, 0)), listOf("function"))
        val original = Span.obtain(0, TextStyle.makeStyle(99, true))
        val spans = semantic.merge(0, listOf(original, Span.obtain(8, 88)))
        assertEquals(listOf(0, 2, 5, 8), spans.map { it.column })
        assertEquals(listOf(99, EditorColorScheme.FUNCTION_NAME, 99, 88), spans.map { it.foregroundColorId })
        assertTrue(TextStyle.isNoCompletion(spans[1].style))
        assertEquals(99, original.foregroundColorId)
        semantic.clear()
        assertSame(original, semantic.merge(0, listOf(original)).single())
    }

    @Test fun `semantic token offsets reset their columns on the next line`() {
        val semantic = PythonSemanticStyles()
        semantic.update(JSONArray(listOf(1, 5, 4, 0, 0, 0, 6, 3, 1, 0, 2, 1, 5, 0, 0)), listOf("class", "parameter"))
        assertEquals(listOf(5, 11), semantic.lines.getValue(1).map { it.start })
        assertEquals(1, semantic.lines.getValue(3).single().start)
        assertEquals(EditorColorScheme.ATTRIBUTE_NAME, semantic.lines.getValue(1)[1].color)
    }
}
