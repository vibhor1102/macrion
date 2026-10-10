/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source
import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedFlowAuthoringTest {
    @Test fun `creating a flow keeps existing setup and escapes its title with a unique name`() {
        val original = "flow_1 = 9\n# Keep setup\n"
        val updated = AdvancedFlowAuthoring.create(analysis(original), "Collect \"reward\"\nNext", true)
        assertTrue(updated.startsWith(original))
        assertTrue(updated.contains("def flow_2():"))
        assertEquals("Collect \"reward\"\nNext", org.json.JSONTokener(updated.lines().first { it.trimStart().startsWith("\"") }.trim()).nextValue())
        assertTrue(updated.endsWith(", flow_2)\n"))
        assertEquals(1, Regex("macro.start_routine").findAll(updated).count())
    }
    @Test fun `a reusable flow can be created without automatic startup`() {
        val updated = AdvancedFlowAuthoring.create(analysis(""), "Helper", false)
        assertTrue(updated.contains("def flow_1():"))
        assertFalse(updated.contains("start_routine"))
    }
    @Test fun `required arguments prevent inventing a startup call`() {
        val body = PythonSourceBlock("body", emptyList(), "Body")
        val definition = PythonSourceStatement("function", "FunctionDef", "def work(required):", PythonSourceSpan(0, 19),
            emptyList(), listOf(body), functionParameters = PythonSourceFunctionParameters("parameters", PythonSourceSpan(9, 17),
                "required", listOf(PythonSourceParameter("required"))))
        val unit = AdvancedEditorUnit("flow", "Work", "work", emptyList(), definition, body)
        assertThrows(IllegalArgumentException::class.java) { AdvancedFlowAuthoring.setStartup(analysis("def work(required):\n    pass\n"), unit, true) }
    }
    private fun analysis(source: String) = PythonSourceAnalysis(source, "revision", true, emptyList(), emptyList(),
        rootBlock = PythonSourceBlock("statement", emptyList(), "Program"))
}
