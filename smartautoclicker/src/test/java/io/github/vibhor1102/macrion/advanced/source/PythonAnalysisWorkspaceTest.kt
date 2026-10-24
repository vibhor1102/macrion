/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PythonAnalysisWorkspaceTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `analysis tracks complete unsaved projects and rewrites only changed sources`() {
        val root = temporary.newFolder()
        val workspace = PythonAnalysisWorkspace(root)
        val files = mapOf("program.py" to "from army import work\n", "army.py" to "def unfinished(\r\n",
            "recovery/__init__.py" to "from .logic import recover\n", "recovery/logic.py" to "def recover(): pass\n")
        assertEquals(files.keys.associateWith { 1 }, workspace.synchronize(files))
        assertEquals(files.getValue("army.py"), File(root, "army.py").readText())
        assertTrue(workspace.synchronize(files).isEmpty())
        val changed = files + ("army.py" to "def work() -> str: return 'ready'\n")
        assertEquals(mapOf("army.py" to 2), workspace.synchronize(changed))
        assertEquals(changed.getValue("army.py"), File(root, "army.py").readText())
        assertEquals(files.getValue("recovery/logic.py"), File(root, "recovery/logic.py").readText())
    }

    @Test fun `deleted and renamed helpers leave neither stale code nor empty packages`() {
        val root = temporary.newFolder()
        val workspace = PythonAnalysisWorkspace(root)
        workspace.synchronize(mapOf("program.py" to "", "recovery/logic.py" to "old source"))
        val changes = workspace.synchronize(mapOf("program.py" to "", "army.py" to "new source"))
        assertEquals(mapOf("recovery/logic.py" to 3, "army.py" to 1), changes)
        assertFalse(File(root, "recovery").exists())
        assertEquals("new source", File(root, "army.py").readText())
    }

    @Test fun `invalid paths are rejected before removing or rewriting any analysis files`() {
        val root = temporary.newFolder()
        val workspace = PythonAnalysisWorkspace(root)
        val files = mapOf("program.py" to "original", "army.py" to "owned")
        workspace.synchronize(files)
        assertThrows(IllegalArgumentException::class.java) {
            workspace.synchronize(mapOf("program.py" to "replaced", "../outside.py" to "invalid"))
        }
        assertEquals("original", File(root, "program.py").readText())
        assertEquals("owned", File(root, "army.py").readText())
        assertTrue(workspace.synchronize(files).isEmpty())
    }
}
