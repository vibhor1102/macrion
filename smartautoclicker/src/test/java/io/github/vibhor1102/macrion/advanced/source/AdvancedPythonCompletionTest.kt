/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import io.github.rosemoe.sora.lang.EmptyLanguage
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.lang.completion.CompletionPublisher
import io.github.rosemoe.sora.lang.styling.MappedSpans
import io.github.rosemoe.sora.lang.styling.Span
import io.github.rosemoe.sora.lang.styling.Styles
import io.github.rosemoe.sora.lang.styling.TextStyle
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.vibhor1102.macrion.resources.ResourceTestUtils
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedPythonCompletionTest {
    private val root = ResourceTestUtils.findRepositoryRoot()
    private val api = AdvancedPythonApi(File(root, "tools/vscode-macrion/typings/macrion/__init__.pyi").readText(),
        File(root, "tools/vscode-macrion/typings/resource-parameters.json").readText())

    @Test fun `Sora completion replaces a resource literal with its stable key and follows changed drafts`() {
        val editor = CodeEditor(RuntimeEnvironment.getApplication())
        var resources = listOf(PythonResource("imageTargets", "image_123", "Start battle"),
            PythonResource("gestures", "gesture_1", "Start swipe"))
        val language = AdvancedPythonLanguage(EmptyLanguage(), api) { resources }
        try {
            fun suggestions(source: String, offset: Int): CompletionPublisher {
                editor.setText(source)
                val publisher = CompletionPublisher(Handler(Looper.getMainLooper()), {}, Language.INTERRUPTION_LEVEL_NONE)
                language.requireAutoComplete(ContentReference(editor.text), editor.text.indexer.getCharPosition(offset), publisher, Bundle())
                publisher.updateList(true)
                shadowOf(Looper.getMainLooper()).idle()
                return publisher
            }
            assertEquals(4, suggestions("macro.det", 9).items.size)
            assertEquals(0, suggestions("", 0).items.size)
            val source = "macro.detect_image('StaOLD', threshold=5)"
            val offset = source.indexOf("OLD")
            val item = suggestions(source, offset).items.single()
            assertEquals("Start battle", item.label.toString())
            item.performCompletion(editor, editor.text, 0, offset)
            assertEquals("macro.detect_image('image_123', threshold=5)", editor.text.toString())
            assertEquals(editor.text.toString().indexOf(", threshold"), editor.cursor.left().index)
            resources = listOf(PythonResource("imageTargets", "next", "Start next"))
            assertEquals("Start next", suggestions("macro.detect_image('Sta", 23).items.single().label.toString())
        } finally { language.destroy(); editor.release() }
    }

    @Test fun `string completion gate opens only for owned resource arguments`() {
        val editor = CodeEditor(RuntimeEnvironment.getApplication())
        val completion = AdvancedPythonAutoCompletion(editor, api)
        try {
            fun blocked(source: String): Boolean {
                editor.setText(source)
                editor.setSelection(0, source.length)
                // Model the NO_COMPLETION flag applied to string/comment spans by TextMate.
                val spans = MappedSpans.Builder().apply { add(0, Span.obtain(0, TextStyle.NO_COMPLETION_BIT)) }.build()
                editor.setStyles(Styles(spans))
                return completion.checkNoCompletion()
            }
            assertFalse(blocked("macro.detect_image('ready"))
            assertTrue(blocked("macro.report('ready"))
            assertTrue(blocked("# macro.detect_image('ready"))
            assertTrue(blocked("macro.detect_image(f'ready"))
        } finally { completion.isEnabled = false; editor.release() }
    }
}
