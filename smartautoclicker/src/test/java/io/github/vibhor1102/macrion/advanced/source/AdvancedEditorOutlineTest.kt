/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdvancedEditorOutlineTest {
    @Test
    fun `first flow replaces the implicit empty program selection`() {
        val controller = AdvancedEditorOutlineController()
        val initial = controller.update(analysis("pass\n", statement("pass\n", "statement/0", "Pass", "pass")))
        assertEquals("program.py", initial.selectedUnit!!.title)
        val source = "pass\ndef flow():\n    pass\nmacro.start_routine('Battle', flow)\n"
        val flow = function(source, "statement/1", "flow", "def flow():\n    pass",
            statement(source, "statement/1/body/0", "Pass", "pass"))
        val state = controller.update(analysis(source, statement(source, "statement/0", "Pass", "pass"),
            flow, launch(source, "statement/2", "Battle", "flow")))
        assertEquals("Battle", state.selectedUnit!!.title)
        assertEquals("flow", state.selectedUnit!!.functionName)
    }

    @Test
    fun `explicit program selection is preserved when a flow appears`() {
        val controller = AdvancedEditorOutlineController()
        val initial = controller.update(analysis("pass\n", statement("pass\n", "statement/0", "Pass", "pass")))
        controller.selectUnit(initial.selectedUnit!!.key)
        val source = "pass\ndef flow():\n    pass\nmacro.start_routine('Battle', flow)\n"
        val flow = function(source, "statement/1", "flow", "def flow():\n    pass",
            statement(source, "statement/1/body/0", "Pass", "pass"))
        val state = controller.update(analysis(source, statement(source, "statement/0", "Pass", "pass"),
            flow, launch(source, "statement/2", "Battle", "flow")))
        assertEquals("program.py", state.selectedUnit!!.title)
        assertEquals(null, state.selectedUnit!!.functionName)
    }

    @Test
    fun `If and Else share one owner and collapse together without a Then heading`() {
        val source = "if ready:\n    macro.tap(1, 2)\nelse:\n    macro.sleep(1)\nmacro.stop_macro()\n"
        val tap = statement(source, "statement/0/body/0", "Expr", "macro.tap(1, 2)")
        val wait = statement(source, "statement/0/orelse/0", "Expr", "macro.sleep(1)")
        val condition = statement(source, "statement/0", "If", source.substringBefore("\nmacro.stop_macro"),
            blocks = listOf(block("statement/0/body", tap), block("statement/0/orelse", wait, label = "Else")))
        val stop = statement(source, "statement/1", "Expr", "macro.stop_macro()")
        val controller = AdvancedEditorOutlineController()
        val state = controller.update(analysis(source, condition, stop))
        val owner = state.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().first()
        val branch = state.rows.filterIsInstance<AdvancedEditorOutlineRow.Branch>().single()
        assertEquals("Else", branch.label)
        assertEquals(owner.depth, branch.depth)
        assertEquals(owner.ancestorKeys, branch.ancestorKeys)
        assertEquals(condition.id, branch.owner.id)
        assertEquals(listOf(0, 1, 1, 0), state.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().map { it.depth })
        assertEquals(listOf(owner.key), state.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>()[1].ancestorKeys)
        assertEquals(3, state.rows.filterIsInstance<AdvancedEditorOutlineRow.Add>().size)

        val collapsed = controller.toggleCollapsed(owner.key)
        assertEquals(listOf(condition.id, stop.id), collapsed.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>()
            .map { it.statement.id })
        assertTrue(collapsed.rows.none { it is AdvancedEditorOutlineRow.Branch })
        assertEquals(1, collapsed.rows.filterIsInstance<AdvancedEditorOutlineRow.Add>().size)
    }

    @Test
    fun `empty body hides its sole pass but still has a precise Add destination`() {
        val source = "if ready:\n    pass\n"
        val pass = statement(source, "statement/0/body/0", "Pass", "pass")
        val condition = statement(source, "statement/0", "If", source.trimEnd(),
            blocks = listOf(block("statement/0/body", pass)))
        val state = AdvancedEditorOutlineController().update(analysis(source, condition))
        assertEquals(listOf("If"), state.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().map { it.summary })
        val bodyAdd = state.rows.filterIsInstance<AdvancedEditorOutlineRow.Add>().first()
        assertEquals("statement/0/body", bodyAdd.block.id)
        assertEquals(1, bodyAdd.depth)
        assertEquals(listOf(state.rows.first().key), bodyAdd.ancestorKeys)
    }

    @Test
    fun `units preserve Program order and default to launched function without duplicating callable bodies`() {
        val source = "import math\ndef helper():\n    pass\ndef battle():\n    macro.stop_macro()\n" +
            "macro.start_routine('Battle', battle)\nmacro.start_routine('Again', battle)\n"
        val imported = statement(source, "statement/0", "Import", "import math")
        val helper = function(source, "statement/1", "helper", "def helper():\n    pass",
            statement(source, "statement/1/body/0", "Pass", "pass"))
        val battle = function(source, "statement/2", "battle", "def battle():\n    macro.stop_macro()",
            statement(source, "statement/2/body/0", "Expr", "macro.stop_macro()"))
        val first = launch(source, "statement/3", "Battle", "battle")
        val second = launch(source, "statement/4", "Again", "battle")
        val controller = AdvancedEditorOutlineController()
        val state = controller.update(analysis(source, imported, helper, battle, first, second))
        assertEquals(listOf(null, "helper", "battle"), state.units.map { it.functionName })
        assertEquals("Battle", state.selectedUnit!!.title)
        assertEquals(listOf("Battle", "Again"), state.selectedUnit!!.routineLabels)
        assertEquals(listOf("statement/2/body/0"), state.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>()
            .map { it.statement.id })
        val program = controller.selectUnit(state.units.first().key)
        assertEquals(listOf(imported.id, helper.id, battle.id, first.id, second.id), program.selectedUnit!!.block.statements
            .map { it.id })
    }

    @Test
    fun `routine lookup uses Python normalized names and keeps generic function bodies accessible`() {
        val source = "def helper[T]():\n    pass\ndef K():\n    macro.stop_macro()\nmacro.start_routine('Main', K)\n"
        val helper = statement(source, "statement/0", "FunctionDef", "def helper[T]():\n    pass",
            blocks = listOf(block("statement/0/body", statement(source, "statement/0/body/0", "Pass", "pass"))))
        val callable = function(source, "statement/1", "K", "def K():\n    macro.stop_macro()",
            statement(source, "statement/1/body/0", "Expr", "macro.stop_macro()"))
        val launched = launch(source, "statement/2", "Main", "K").let { original ->
            original.copy(expressions = original.expressions.map { expression ->
                if (expression.id.endsWith("/argument/1")) expression.copy(value = PythonSourceValue.Reference("K")) else expression
            })
        }
        val state = AdvancedEditorOutlineController().update(analysis(source, helper, callable, launched))
        assertEquals(listOf(null, "helper", "K"), state.units.map { it.functionName })
        assertEquals("Main", state.selectedUnit!!.title)
        assertEquals("K", state.selectedUnit!!.functionName)
    }

    @Test
    fun `unchanged analyses keep selection focus and collapse instead of creating new keys`() {
        val source = "if ready:\n    pass\n"
        val fixture = groupAnalysis(source)
        val controller = AdvancedEditorOutlineController()
        val initial = controller.update(fixture)
        val owner = initial.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().single()
        val body = initial.rows.filterIsInstance<AdvancedEditorOutlineRow.Add>().first()
        controller.toggleCollapsed(owner.key)
        controller.focusBlock(body.blockKey)
        val next = controller.update(fixture.copy(revision = "next identical analysis"))
        assertEquals(initial.selectedUnit!!.key, next.selectedUnit!!.key)
        assertEquals(setOf(owner.key), next.collapsedKeys)
        assertEquals(body.blockKey, next.focusPath.last().blockKey)
        assertEquals(listOf(body.key), next.rows.map { it.key })
    }

    @Test
    fun `trusted duplicate insertion preserves old collapsed sibling and does not collapse new one`() {
        val group = "if ready:\n    pass\n"
        val controller = AdvancedEditorOutlineController()
        val initial = controller.update(groupAnalysis(group + group))
        val oldRows = initial.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>()
        controller.toggleCollapsed(oldRows.first().key)
        val receipt = PythonSourceTextPatch(PythonSourceSpan(0, 0), "", group)
        val next = controller.update(groupAnalysis(group + group + group), receipt)
        val rows = next.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>()
        assertNotEquals(oldRows.first().key, rows[0].key)
        assertEquals(oldRows.first().key, rows[1].key)
        assertEquals(oldRows.last().key, rows[2].key)
        assertTrue(rows[0].expanded)
        assertFalse(rows[1].expanded)
        assertTrue(rows[2].expanded)
    }

    @Test
    fun `untrusted identical insertion drops ambiguous collapse instead of applying it to another step`() {
        val group = "if ready:\n    pass\n"
        val controller = AdvancedEditorOutlineController()
        val initial = controller.update(groupAnalysis(group + group))
        val old = initial.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().first()
        controller.toggleCollapsed(old.key)
        val next = controller.update(groupAnalysis(group + group + group))
        assertTrue(next.collapsedKeys.isEmpty())
        assertTrue(next.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().all { it.expanded })
    }

    @Test
    fun `append after AST end preserves selected callable and existing body navigation`() {
        val original = "def battle():\n    if ready:\n        pass\n"
        val appended = "    macro.report('Added')\n"
        fun fixture(source: String, added: Boolean): PythonSourceAnalysis {
            val pass = statement(source, "statement/0/body/0/body/0", "Pass", "pass")
            val condition = statement(source, "statement/0/body/0", "If", "if ready:\n        pass",
                blocks = listOf(block("statement/0/body/0/body", pass)))
            val children = listOf(condition) + if (added) listOf(statement(source, "statement/0/body/1", "Expr",
                "macro.report('Added')")) else emptyList()
            return analysis(source, function(source, "statement/0", "battle", source.trimEnd(), *children.toTypedArray()))
        }
        val controller = AdvancedEditorOutlineController()
        val initial = controller.update(fixture(original, false))
        val condition = initial.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().single()
        controller.toggleCollapsed(condition.key)
        controller.focusBlock(initial.rows.filterIsInstance<AdvancedEditorOutlineRow.Add>().last().blockKey)
        val next = controller.update(fixture(original + appended, true),
            PythonSourceTextPatch(PythonSourceSpan(original.length, original.length), "", appended))
        assertEquals(initial.selectedUnit!!.key, next.selectedUnit!!.key)
        assertEquals(setOf(condition.key), next.collapsedKeys)
        assertEquals(initial.selectedUnit!!.title, next.focusPath.last().title)
        assertEquals(listOf("If", "Report"), next.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().map { it.summary })
    }

    @Test
    fun `sibling move receipt keeps identical container and descendant identities with their owner`() {
        val group = "if ready:\n    pass\n"
        val source = group + group
        val fixture = groupAnalysis(source)
        val controller = AdvancedEditorOutlineController()
        val initial = controller.update(fixture)
        val oldRows = initial.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>()
        val firstBody = initial.rows.filterIsInstance<AdvancedEditorOutlineRow.Add>().first()
        controller.toggleCollapsed(oldRows[0].key)
        controller.focusBlock(firstBody.blockKey)
        val receipt = PythonSourceTextPatch(PythonSourceSpan(0, source.length - 1), source.dropLast(1), source.dropLast(1))
        val moved = controller.update(fixture, receipt, "statement/0", 1)
        assertEquals(firstBody.blockKey, moved.focusPath.last().blockKey)
        assertEquals("statement/1/body", moved.focusPath.last().block.id)
        val whole = controller.clearFocus().rows.filterIsInstance<AdvancedEditorOutlineRow.Step>()
        assertEquals(oldRows[1].key, whole[0].key)
        assertEquals(oldRows[0].key, whole[1].key)
        assertTrue(whole[0].expanded)
        assertFalse(whole[1].expanded)
    }

    @Test
    fun `invalid Python shows no stale editable rows and restores navigation when repaired`() {
        val source = "if ready:\n    pass\n"
        val fixture = groupAnalysis(source)
        val controller = AdvancedEditorOutlineController()
        val initial = controller.update(fixture)
        val step = initial.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().single()
        controller.toggleCollapsed(step.key)
        val invalid = controller.update(fixture.copy(source = "if ready(\n", valid = false, statements = emptyList(), rootBlock = null))
        assertTrue(invalid.rows.isEmpty())
        assertTrue(controller.clearFocus().rows.isEmpty())
        assertTrue(controller.selectUnit(initial.selectedUnit!!.key).rows.isEmpty())
        val restored = controller.update(fixture)
        assertEquals(setOf(step.key), restored.collapsedKeys)
        assertEquals(step.key, restored.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().single().key)
    }

    @Test
    fun `branch focus displays selected subtree and returns to unchanged routine outline`() {
        val source = "if ready:\n    pass\nelse:\n    macro.stop_macro()\n"
        val condition = statement(source, "statement/0", "If", source.trimEnd(), blocks = listOf(
            block("statement/0/body", statement(source, "statement/0/body/0", "Pass", "pass")),
            block("statement/0/orelse", statement(source, "statement/0/orelse/0", "Expr", "macro.stop_macro()"), label = "Else")))
        val controller = AdvancedEditorOutlineController()
        val initial = controller.update(analysis(source, condition))
        val branch = initial.rows.filterIsInstance<AdvancedEditorOutlineRow.Branch>().single()
        val focused = controller.focusBlock(branch.blockKey)
        assertEquals(listOf("program.py", "If · Else"), focused.focusPath.map { it.title })
        assertEquals(listOf("Stop macro"), focused.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().map { it.summary })
        assertEquals(0, focused.rows.first().depth)
        assertEquals(initial.rows.map { it.key }, controller.clearFocus().rows.map { it.key })
    }

    @Test
    fun `recognized execution group name labels the row and focused branch`() {
        val source = "with macro.execution_group('Collect reward', policy='wait') as group:\n    pass\n"
        val pass = statement(source, "statement/0/body/0", "Pass", "pass")
        val group = statement(source, "statement/0", "With", source.trimEnd(),
            blocks = listOf(block("statement/0/body", pass))).let { statement ->
            val policyStart = source.indexOf("'wait'")
            statement.copy(fields = listOf(PythonSourceLiteral("policy", "text",
                PythonSourceSpan(policyStart, policyStart + 6), "'wait'", "wait")),
                executionGroup = PythonSourceExecutionGroup("Collect reward", "wait", statement.span, statement.title))
        }
        val controller = AdvancedEditorOutlineController()
        val state = controller.update(analysis(source, group))
        val row = state.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().single()
        assertEquals("Collect reward", row.summary)
        assertEquals(AdvancedEditorSymbol.GROUP, row.symbol)
        val body = state.rows.filterIsInstance<AdvancedEditorOutlineRow.Add>().first()
        assertEquals(listOf("program.py", "Collect reward"), controller.focusBlock(body.blockKey).focusPath.map { it.title })
    }

    @Test
    fun `generic with retains its existing literal or Group summary`() {
        val source = "with open('progress.txt'):\n    pass\n"
        val generic = statement(source, "statement/0", "With", source.trimEnd(),
            blocks = listOf(block("statement/0/body", statement(source, "statement/0/body/0", "Pass", "pass"))))
        val plain = AdvancedEditorOutlineController().update(analysis(source, generic))
        assertEquals("Group", plain.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().single().summary)

        val start = source.indexOf("'progress.txt'")
        val literal = generic.copy(fields = listOf(PythonSourceLiteral("name", "text",
            PythonSourceSpan(start, start + "'progress.txt'".length), "'progress.txt'", "progress.txt")))
        val legacy = AdvancedEditorOutlineController().update(analysis(source, literal))
        assertEquals("progress.txt", legacy.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().single().summary)
    }

    @Test
    fun `matched tap uses the precise parent block match without leaking sibling aliases`() {
        val source = "if group.allowed:\n    macro.tap(group.match('reward').center_x, group.match('reward').center_y)\n"
        val tapText = source.lineSequence().drop(1).first().trim()
        val tap = statement(source, "statement/0/body/0", "Expr", tapText).let { statement ->
            statement.copy(matchedTap = PythonSourceMatchedTap("group", "reward", statement.span, tapText))
        }
        val body = block("statement/0/body", tap).copy(imageResults = listOf(
            PythonSourceImageResult("group", "start_button", alias = "start"),
            PythonSourceImageResult("group", "reward_button", alias = "reward"),
            PythonSourceImageResult("other", "wrong_button", alias = "reward"),
        ))
        val condition = statement(source, "statement/0", "If", source.trimEnd(), blocks = listOf(body))
        val state = AdvancedEditorOutlineController().update(analysis(source, condition))
        val tapRow = state.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().last()
        assertEquals("Click reward_button", tapRow.summary)
        assertEquals(AdvancedEditorSymbol.TAP, tapRow.symbol)

        val outsideScope = AdvancedEditorOutlineController().update(analysis(source, tap))
        assertEquals("Click", outsideScope.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().single().summary)
    }

    @Test
    fun `ordinary coordinate tap retains its first coordinate summary`() {
        val source = "macro.tap(100, 200)\n"
        val start = source.indexOf("100")
        val tap = statement(source, "statement/0", "Expr", source.trimEnd(), expressions = listOf(
            PythonSourceExpression("statement/0/expression/argument/0", PythonSourceSpan(start, start + 3),
                "100", PythonSourceValue.IntegerLiteral(100))))
        val state = AdvancedEditorOutlineController().update(analysis(source, tap))
        assertEquals("Click 100", state.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().single().summary)
    }

    @Test
    fun `cancellation handler is concise only for the exact macro cancellation branch`() {
        val source = "try:\n    pass\nexcept macro.GroupCancelled:\n    pass\n"
        val guarded = statement(source, "statement/0/body/0", "Pass", "pass")
        val recovered = statement(source, "statement/0/handler/0", "Pass", "pass", startAt = source.indexOf("except"))
        val handler = statement(source, "statement/0", "Try", source.trimEnd(), blocks = listOf(
            block("statement/0/body", guarded),
            block("statement/0/handler", recovered, label = "Except macro.GroupCancelled"),
        ))
        val state = AdvancedEditorOutlineController().update(analysis(source, handler))
        assertEquals("Handle cancellation", state.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().single().summary)
        assertEquals("Except macro.GroupCancelled", state.rows.filterIsInstance<AdvancedEditorOutlineRow.Branch>().single().label)

        val generic = handler.copy(blocks = listOf(handler.blocks.first(), handler.blocks.last().copy(label = "Except Exception")))
        val genericState = AdvancedEditorOutlineController().update(analysis(source, generic))
        assertEquals("try:", genericState.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().single().summary)
    }

    @Test
    fun `exact scoped admission guard shows Run and Skipped without changing source blocks`() {
        val source = "if group.allowed:\n    pass\nelse:\n    macro.report('Skipped')\n"
        val condition = statement(source, "statement/0", "If", source.trimEnd(), blocks = listOf(
            block("statement/0/body", statement(source, "statement/0/body/0", "Pass", "pass"))
                .copy(entryResults = listOf(PythonSourceEntryResult("group", "Collect reward"))),
            block("statement/0/orelse", statement(source, "statement/0/orelse/0", "Expr", "macro.report('Skipped')"), label = "Else"),
        ))
        val controller = AdvancedEditorOutlineController()
        val state = controller.update(analysis(source, condition))
        val row = state.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().first()
        val branch = state.rows.filterIsInstance<AdvancedEditorOutlineRow.Branch>().single()
        assertEquals("Run", row.summary)
        assertEquals("Skipped", branch.label)
        assertEquals("Else", branch.block.label)
        assertEquals("if group.allowed:", row.statement.title)
        assertEquals(listOf("program.py", "Run · Skipped"), controller.focusBlock(branch.blockKey).focusPath.map { it.title })
    }

    @Test
    fun `unrelated conditions and unrecognized allowed checks keep ordinary If and Else labels`() {
        listOf(
            "if group.allowed:" to emptyList(),
            "if other.allowed:" to listOf(PythonSourceEntryResult("group")),
            "if ready:" to listOf(PythonSourceEntryResult("group")),
            "if group.allowed is True:" to listOf(PythonSourceEntryResult("group")),
        ).forEach { (header, entries) ->
            val source = "$header\n    pass\nelse:\n    macro.stop_macro()\n"
            val condition = statement(source, "statement/0", "If", source.trimEnd(), blocks = listOf(
                block("statement/0/body", statement(source, "statement/0/body/0", "Pass", "pass"))
                    .copy(entryResults = entries),
                block("statement/0/orelse", statement(source, "statement/0/orelse/0", "Expr", "macro.stop_macro()"), label = "Else"),
            ))
            val state = AdvancedEditorOutlineController().update(analysis(source, condition))
            assertEquals(header, "If", state.rows.filterIsInstance<AdvancedEditorOutlineRow.Step>().first().summary)
            assertEquals(header, "Else", state.rows.filterIsInstance<AdvancedEditorOutlineRow.Branch>().single().label)
        }
    }

    private fun groupAnalysis(source: String): PythonSourceAnalysis {
        val group = "if ready:\n    pass"
        val statements = mutableListOf<PythonSourceStatement>()
        var offset = 0
        while (offset < source.length) {
            val start = source.indexOf(group, offset)
            if (start < 0) break
            val id = "statement/${statements.size}"
            val pass = statement(source, "$id/body/0", "Pass", "pass", startAt = start)
            statements += statement(source, id, "If", group, startAt = start, blocks = listOf(block("$id/body", pass)))
            offset = start + group.length
        }
        return analysis(source, *statements.toTypedArray())
    }

    private fun analysis(source: String, vararg statements: PythonSourceStatement): PythonSourceAnalysis {
        val nodes = statements.toList()
        return PythonSourceAnalysis(source, source.hashCode().toString(), true, emptyList(), nodes,
            PythonSourceBlock("Program", nodes, "statement", canInsert = true))
    }

    private fun block(id: String, vararg statements: PythonSourceStatement, label: String = "Body") =
        PythonSourceBlock(label, statements.toList(), id, canInsert = true)

    private fun function(source: String, id: String, name: String, text: String, vararg body: PythonSourceStatement) =
        statement(source, id, "FunctionDef", text, blocks = listOf(block("$id/body", *body)), title = "def $name():")

    private fun launch(source: String, id: String, label: String, name: String): PythonSourceStatement {
        val text = "macro.start_routine('$label', $name)"
        val start = source.indexOf(text)
        return statement(source, id, "Expr", text, expressions = listOf(
            PythonSourceExpression("$id/expression/argument/0", PythonSourceSpan(start + text.indexOf('\''),
                start + text.lastIndexOf('\'') + 1), "'$label'", PythonSourceValue.TextLiteral(label)),
            PythonSourceExpression("$id/expression/argument/1", PythonSourceSpan(start + text.lastIndexOf(name),
                start + text.lastIndexOf(name) + name.length), name, PythonSourceValue.Reference(name))))
    }

    private fun statement(
        source: String, id: String, kind: String, text: String, startAt: Int = 0,
        blocks: List<PythonSourceBlock> = emptyList(), expressions: List<PythonSourceExpression> = emptyList(),
        title: String = text.substringBefore('\n'),
    ): PythonSourceStatement {
        val start = source.indexOf(text, startAt)
        require(start >= 0) { "Fixture source does not contain $text" }
        return PythonSourceStatement(id, kind, title, PythonSourceSpan(start, start + text.length), emptyList(), blocks,
            canDelete = true, canInsertBefore = true, expressions = expressions)
    }
}
