/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import org.junit.Assert.*
import org.junit.Test

class AdvancedConditionalBranchesTest {
    @Test fun `Else preserves nesting and an inline body comment`() {
        val source = "def flow():\n    if ready:\n        macro.tap(1, 2) # target\n    macro.report('Next')\n"
        val condition = condition(source, "if ready:", "macro.tap(1, 2)")
        val patch = requireNotNull(condition.addElsePatch(source))
        assertEquals("def flow():\n    if ready:\n        macro.tap(1, 2) # target\n    else:\n        pass\n    macro.report('Next')\n",
            source.replaceRange(patch.span.start, patch.span.end, patch.replacementText))
    }
    @Test fun `Else cannot be added twice`() {
        val source = "if ready:\n    pass\nelse:\n    pass\n"
        val condition = condition(source, "if ready:", "pass").copy(blocks = listOf(
            PythonSourceBlock("Body", emptyList()), PythonSourceBlock("Else", emptyList())))
        assertNull(condition.addElsePatch(source))
    }
    private fun condition(source: String, header: String, last: String) = PythonSourceStatement(
        "condition", "If", header, PythonSourceSpan(source.indexOf(header), source.indexOf(last) + last.length),
        emptyList(), listOf(PythonSourceBlock("Body", emptyList())))
}
