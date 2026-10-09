/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Controlled suspend calls exercise editing races without Android, Python, or authored execution. */
@OptIn(ExperimentalCoroutinesApi::class)
class SourceEditorProofControllerTest {

    @Test
    fun `child edit receipt survives parsing but unrelated typing drops it`() = runTest {
        val source = "attempts = 5\n"
        withEditor(source) { proof ->
            runCurrent()
            proof.service.analyses.single().result.complete(analysis(source))
            runCurrent()
            val field = literal(source, "5")
            val receipt = PythonSourceTextPatch(field.span, "5", "7")
            val updated = "attempts = 7\n"
            proof.controller.setSource(updated, receipt)
            assertEquals(receipt, proof.state.lastSourcePatch)
            runCurrent()
            proof.service.analyses.last().result.complete(analysis(updated))
            runCurrent()
            assertEquals(receipt, proof.state.lastSourcePatch)

            proof.controller.setSource("attempts = 8\n")
            assertNull(proof.state.lastSourcePatch)
            assertNull(proof.state.lastStructureRequest)
        }
    }

    @Test
    fun `receipt which does not describe the exact child source is discarded`() = runTest {
        val source = "attempts = 5\n"
        withEditor(source) { proof ->
            val receipt = PythonSourceTextPatch(literal(source, "5").span, "5", "7")
            proof.controller.setSource("attempts = 9\n", receipt,
                PythonSourceStructureRequest.Delete("stale", "statement/0"))
            assertNull(proof.state.lastSourcePatch)
            assertNull(proof.state.lastStructureRequest)
            assertEquals("attempts = 9\n", proof.state.source)
        }
    }

    @Test
    fun `older parsing cannot replace the source or projection from newer typing`() = runTest {
        withEditor("attempts = 5\n") { proof ->
            runCurrent()
            val oldRequest = proof.service.analyses.single()
            val editedSource = "attempts = 7  # preserve this comment\n"

            proof.controller.setSource(editedSource)
            assertEquals(editedSource, proof.state.source)
            assertNull(proof.state.analysis)
            assertFalse(proof.state.canEditStructure)
            assertEquals(listOf(editedSource), proof.saved)
            runCurrent()

            val currentAnalysis = analysis(editedSource)
            proof.service.analyses.last().result.complete(currentAnalysis)
            runCurrent()
            val freshState = proof.state

            // The earlier backend work completes after the latest projection is already visible.
            oldRequest.result.complete(analysis(oldRequest.source))
            runCurrent()
            assertEquals(freshState, proof.state)
            assertEquals(currentAnalysis, proof.state.analysis)
            assertEquals(listOf(editedSource), proof.saved)
        }
    }

    @Test
    fun `invalid drafts remain exact and immediately revoke the previous structural projection`() = runTest {
        withEditor("attempts = 5\n") { proof ->
            runCurrent()
            val previous = analysis(proof.state.source, literal(proof.state.source, "5"))
            proof.service.analyses.single().result.complete(previous)
            runCurrent()
            assertTrue(proof.state.canEditStructure)

            val draft = "# 🙂 keep whitespace\r\nif attempts >\r\n    \t"
            proof.controller.setSource(draft)
            assertEquals(draft, proof.state.source)
            assertNull(proof.state.analysis)
            assertFalse(proof.state.canEditStructure)
            assertEquals(listOf(draft), proof.saved)

            proof.controller.applyLiteral(previous.statements.single().fields.single(), "9")
            assertTrue(proof.service.patches.isEmpty())
            runCurrent()
            val invalid = analysis(draft, valid = false)
            proof.service.analyses.last().result.complete(invalid)
            runCurrent()

            assertEquals(draft, proof.state.source)
            assertEquals(invalid, proof.state.analysis)
            assertFalse(proof.state.isAnalyzing)
            assertFalse(proof.state.canEditStructure)
            assertEquals(listOf(draft), proof.saved)
        }
    }

    @Test
    fun `a structural patch finishing after newer typing cannot overwrite that draft`() = runTest {
        withEditor("attempts = 5\n") { proof ->
            runCurrent()
            val original = proof.state.source
            val field = literal(original, "5")
            proof.service.analyses.single().result.complete(analysis(original, field))
            runCurrent()

            proof.controller.applyLiteral(field, "12")
            runCurrent()
            val patchRequest = proof.service.patches.single()
            assertTrue(proof.state.isApplying)
            assertFalse(proof.state.canEditStructure)

            val typed = "attempts = 3\n# A newer author edit\n"
            proof.controller.setSource(typed)
            assertFalse(proof.state.isApplying)
            runCurrent()
            proof.service.analyses.last().result.complete(analysis(typed))
            runCurrent()
            val currentState = proof.state

            patchRequest.result.complete(
                PythonSourcePatchResult(true, analysis("attempts = 12\n"), null),
            )
            runCurrent()
            assertEquals(currentState, proof.state)
            assertEquals(listOf(typed), proof.saved)
        }
    }

    @Test
    fun `accepted nested literal change saves exactly the same source used for its new projection`() = runTest {
        val original = "# 🙂 keep this comment\r\ndef battle():\r\n    attempts = 5  # spacing stays\r\n"
        withEditor(original) { proof ->
            runCurrent()
            val field = literal(original, "5")
            val initial = analysis(original, field, nested = true)
            proof.service.analyses.single().result.complete(initial)
            runCurrent()

            proof.controller.applyLiteral(field, "12")
            assertEquals(original, proof.state.source)
            assertTrue(proof.saved.isEmpty())
            runCurrent()
            val request = proof.service.patches.single()
            assertEquals(original, request.source)
            assertEquals(initial.revision, request.patch.revision)
            assertEquals(field.span, request.patch.span)
            assertEquals("5", request.patch.expectedText)

            val edited = original.replaceRange(field.span.start, field.span.end, "12")
            val projected = analysis(edited, literal(edited, "12"), nested = true)
            request.result.complete(PythonSourcePatchResult(true, projected, null))
            runCurrent()

            assertEquals(edited, proof.state.source)
            assertEquals(projected, proof.state.analysis)
            assertEquals(listOf(edited), proof.saved)
            assertFalse(proof.state.isApplying)
            assertTrue(proof.state.canEditStructure)
        }
    }

    @Test
    fun `invalid or unrelated backend patch results preserve the authoritative source`() = runTest {
        withEditor("attempts = 5\n") { proof ->
            runCurrent()
            val original = proof.state.source
            val field = literal(original, "5")
            val initial = analysis(original, field)
            proof.service.analyses.single().result.complete(initial)
            runCurrent()

            for (returned in listOf(analysis("attempts = \n", valid = false), analysis("unrelated = 12\n"))) {
                proof.controller.applyLiteral(field, "12")
                runCurrent()
                proof.service.patches.last().result.complete(PythonSourcePatchResult(true, returned, null))
                runCurrent()
                assertEquals(original, proof.state.source)
                assertEquals(initial, proof.state.analysis)
                assertTrue(proof.saved.isEmpty())
                assertFalse(proof.state.isApplying)
                assertTrue(proof.state.canEditStructure)
            }
        }
    }

    @Test
    fun `nested insertion binds the current block and revision and preserves the rest of the source`() = runTest {
        val original = "# 🙂 keep this comment\r\ndef battle():\r\n    macro.report('ready')  # retain\r\n"
        withEditor(original) { proof ->
            runCurrent()
            val initial = structuralAnalysis(original, nested = true)
            val body = initial.statements.single().blocks.single()
            val before = body.statements.single()
            proof.service.analyses.single().result.complete(initial)
            runCurrent()

            val template = PythonSourceTemplate.Repeat(3)
            proof.controller.insertStatement(body, template, before.id)
            assertEquals(original, proof.state.source)
            assertTrue(proof.saved.isEmpty())
            runCurrent()
            val request = proof.service.structures.single()
            assertEquals(original, request.source)
            assertEquals(
                PythonSourceStructureRequest.Insert(initial.revision, body.id, before.id, template),
                request.request,
            )

            val insertion = "    for _iteration in range(3):\r\n        pass\r\n"
            val offset = original.indexOf("    macro.report")
            val edited = original.replaceRange(offset, offset, insertion)
            val projected = structuralAnalysis(edited, nested = true)
            request.result.complete(
                PythonSourceStructureResult(true, projected, null, PythonSourceTextPatch(PythonSourceSpan(offset, offset), "", insertion)),
            )
            runCurrent()
            assertEquals(edited, proof.state.source)
            assertEquals(projected, proof.state.analysis)
            assertEquals(listOf(edited), proof.saved)
            assertFalse(proof.state.isApplying)
        }
    }

    @Test
    fun `fresh match tap insertion requires the selected current block to expose its binding`() = runTest {
        val original = "macro.report('ready')\n"
        withEditor(original) { proof ->
            runCurrent()
            val initial = structuralAnalysis(original)
            val root = initial.rootBlock!!.copy(imageResults = listOf(PythonSourceImageResult("group", "ready", "Ready action")))
            proof.service.analyses.single().result.complete(initial.copy(rootBlock = root))
            runCurrent()

            val tap = PythonSourceTemplate.TapGroupResult("group")
            proof.controller.insertStatement(root, tap)
            runCurrent()
            assertEquals(PythonSourceStructureRequest.Insert(initial.revision, root.id, null, tap),
                proof.service.structures.single().request)
            proof.service.structures.single().result.complete(
                PythonSourceStructureResult(false, initial.copy(rootBlock = root), "Fixture rejection", null),
            )
            runCurrent()

            proof.controller.insertStatement(root, PythonSourceTemplate.TapGroupResult("missing"))
            proof.controller.insertStatement(root.copy(), tap)
            runCurrent()
            assertEquals(1, proof.service.structures.size)
            assertEquals(original, proof.state.source)
            assertTrue(proof.saved.isEmpty())
        }
    }

    @Test
    fun `code editing revokes a previously available fresh match before analysis completes`() = runTest {
        val original = "macro.report('ready')\n"
        withEditor(original) { proof ->
            runCurrent()
            val initial = structuralAnalysis(original)
            val root = initial.rootBlock!!.copy(imageResults = listOf(PythonSourceImageResult("group", "ready")))
            proof.service.analyses.single().result.complete(initial.copy(rootBlock = root))
            runCurrent()

            val draft = "# guard removed in Python\n" + original
            proof.controller.setSource(draft)
            proof.controller.insertStatement(root, PythonSourceTemplate.TapGroupResult("group"))
            runCurrent()
            assertTrue(proof.service.structures.isEmpty())
            assertEquals(draft, proof.state.source)
            assertNull(proof.state.analysis)

            val next = structuralAnalysis(draft)
            proof.service.analyses.last().result.complete(next)
            runCurrent()
            proof.controller.insertStatement(next.rootBlock!!, PythonSourceTemplate.TapGroupResult("group"))
            runCurrent()
            assertTrue(proof.service.structures.isEmpty())
            assertEquals(listOf(draft), proof.saved)
        }
    }

    @Test
    fun `deleting the last nested statement accepts the exact replacement with pass`() = runTest {
        val original = "def battle():\n    macro.report('ready')\n# stay\n"
        withEditor(original) { proof ->
            runCurrent()
            val initial = structuralAnalysis(original, nested = true)
            val selected = initial.statements.single().blocks.single().statements.single()
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            proof.controller.deleteStatement(selected)
            runCurrent()
            val request = proof.service.structures.single()
            assertEquals(PythonSourceStructureRequest.Delete(initial.revision, selected.id), request.request)

            val removed = "    macro.report('ready')\n"
            val offset = original.indexOf(removed)
            val edited = original.replaceRange(offset, offset + removed.length, "    pass\n")
            request.result.complete(
                PythonSourceStructureResult(
                    true,
                    structuralAnalysis(edited, nested = true),
                    null,
                    PythonSourceTextPatch(PythonSourceSpan(offset, offset + removed.length), removed, "    pass\n"),
                ),
            )
            runCurrent()
            assertEquals(edited, proof.state.source)
            assertEquals(listOf(edited), proof.saved)
            assertTrue(proof.state.canEditStructure)
        }
    }

    @Test
    fun `invalid typing revokes insert and delete authority before its parsing completes`() = runTest {
        withEditor("macro.report('ready')\n") { proof ->
            runCurrent()
            val initial = structuralAnalysis(proof.state.source)
            proof.service.analyses.single().result.complete(initial)
            runCurrent()

            val draft = "if ready:\n"
            proof.controller.setSource(draft)
            proof.controller.insertStatement(initial.rootBlock!!, PythonSourceTemplate.Report("later"))
            proof.controller.deleteStatement(initial.statements.single())
            assertTrue(proof.service.structures.isEmpty())
            assertEquals(draft, proof.state.source)
            assertNull(proof.state.analysis)
            runCurrent()
            proof.service.analyses.last().result.complete(analysis(draft, valid = false))
            runCurrent()
            proof.controller.insertStatement(initial.rootBlock!!, PythonSourceTemplate.Delay(1.0))
            assertTrue(proof.service.structures.isEmpty())
            assertFalse(proof.state.canEditStructure)
            assertEquals(listOf(draft), proof.saved)
        }
    }

    @Test
    fun `equal block and statement copies cannot authorize editing outside the current projection`() = runTest {
        withEditor("macro.report('ready')\n") { proof ->
            runCurrent()
            val current = structuralAnalysis(proof.state.source)
            proof.service.analyses.single().result.complete(current)
            runCurrent()

            proof.controller.insertStatement(current.rootBlock!!.copy(), PythonSourceTemplate.Report("later"))
            proof.controller.deleteStatement(current.statements.single().copy())
            runCurrent()
            assertTrue(proof.service.structures.isEmpty())
            assertTrue(proof.saved.isEmpty())
            assertEquals(current, proof.state.analysis)
        }
    }

    @Test
    fun `late structural result cannot replace a newer authored draft`() = runTest {
        val original = "macro.report('ready')\n"
        withEditor(original) { proof ->
            runCurrent()
            val initial = structuralAnalysis(original)
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            proof.controller.insertStatement(initial.rootBlock!!, PythonSourceTemplate.Report("later"))
            runCurrent()
            val request = proof.service.structures.single()
            assertTrue(proof.state.isApplying)

            val draft = "# newer\nmacro.report('changed')\n"
            proof.controller.setSource(draft)
            runCurrent()
            proof.service.analyses.last().result.complete(structuralAnalysis(draft))
            runCurrent()
            val current = proof.state
            val insertion = "macro.report('later')\n"
            request.result.complete(
                PythonSourceStructureResult(
                    true,
                    structuralAnalysis(original + insertion),
                    null,
                    PythonSourceTextPatch(PythonSourceSpan(original.length, original.length), "", insertion),
                ),
            )
            runCurrent()
            assertEquals(current, proof.state)
            assertEquals(listOf(draft), proof.saved)
        }
    }

    @Test
    fun `invalid exact patch claims and unrelated projections do not change authoritative source`() = runTest {
        val original = "macro.report('ready')\n"
        withEditor(original) { proof ->
            runCurrent()
            val initial = structuralAnalysis(original)
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            val insertion = "macro.report('later')\n"
            val validPatch = PythonSourceTextPatch(PythonSourceSpan(original.length, original.length), "", insertion)
            val projected = structuralAnalysis(original + insertion)
            val rejected = listOf(
                PythonSourceStructureResult(true, projected, null, null),
                PythonSourceStructureResult(true, projected, null, validPatch.copy(span = PythonSourceSpan(-1, 0))),
                PythonSourceStructureResult(true, projected, null, validPatch.copy(span = PythonSourceSpan(2, 1))),
                PythonSourceStructureResult(true, projected, null, validPatch.copy(span = PythonSourceSpan(0, original.length + 1))),
                PythonSourceStructureResult(true, projected, null, validPatch.copy(expectedText = "wrong")),
                PythonSourceStructureResult(true, structuralAnalysis("unrelated = 42\n"), null, validPatch),
                PythonSourceStructureResult(true, analysis(projected.source, valid = false), null, validPatch),
                PythonSourceStructureResult(false, projected, "Unsupported insertion", validPatch),
            )
            for (result in rejected) {
                proof.controller.insertStatement(initial.rootBlock!!, PythonSourceTemplate.Report("later"))
                runCurrent()
                proof.service.structures.last().result.complete(result)
                runCurrent()
                assertEquals(original, proof.state.source)
                assertEquals(initial, proof.state.analysis)
                assertTrue(proof.saved.isEmpty())
                assertFalse(proof.state.isApplying)
                assertTrue(proof.state.canEditStructure)
            }
        }
    }

    @Test
    fun `readonly statements and unavailable before positions never reach the structural service`() = runTest {
        withEditor("macro.report('ready')\n") { proof ->
            runCurrent()
            val initial = structuralAnalysis(proof.state.source)
            val readonlyStatement = initial.statements.single().copy(canInsertBefore = false, canDelete = false)
            val statements = listOf(readonlyStatement)
            val root = initial.rootBlock!!.copy(statements = statements)
            proof.service.analyses.single().result.complete(initial.copy(statements = statements, rootBlock = root))
            runCurrent()

            proof.controller.insertStatement(root, PythonSourceTemplate.Report("later"), "unknown")
            proof.controller.insertStatement(root, PythonSourceTemplate.Report("later"), readonlyStatement.id)
            proof.controller.deleteStatement(readonlyStatement)
            runCurrent()
            assertTrue(proof.service.structures.isEmpty())
            assertTrue(proof.saved.isEmpty())
        }
    }

    @Test
    fun `readonly block denies both append and insertion before an otherwise editable statement`() = runTest {
        withEditor("macro.report('ready')\n") { proof ->
            runCurrent()
            val initial = structuralAnalysis(proof.state.source)
            val root = initial.rootBlock!!.copy(canInsert = false)
            proof.service.analyses.single().result.complete(initial.copy(rootBlock = root))
            runCurrent()
            proof.controller.insertStatement(root, PythonSourceTemplate.Report("later"))
            proof.controller.insertStatement(root, PythonSourceTemplate.Report("later"), initial.statements.single().id)
            runCurrent()
            assertTrue(proof.service.structures.isEmpty())
            assertTrue(proof.saved.isEmpty())
        }
    }

    @Test
    fun `closing cancels only editor work and leaves its caller scope usable`() = runTest {
        withEditor("attempts = 5\n") { proof ->
            runCurrent()
            proof.controller.close()
            runCurrent()
            assertTrue(coroutineContext[Job]!!.isActive)
            assertFalse(proof.state.isAnalyzing)
            assertFalse(proof.state.canEditStructure)

            var otherWorkRan = false
            launch { otherWorkRan = true }
            runCurrent()
            assertTrue(otherWorkRan)
            proof.controller.setSource("attempts = 12\n")
            assertEquals("attempts = 5\n", proof.state.source)
            assertTrue(proof.saved.isEmpty())
        }
    }

    @Test
    fun `replacing a nested expression binds its current field and preserves comments and line endings`() = runTest {
        val original = "# 🙂 keep\r\ndef battle():\r\n    attempts = 2 + 3  # retain\r\n"
        withEditor(original) { proof ->
            runCurrent()
            val field = expression(original, "2 + 3")
            val initial = expressionAnalysis(original, field, nested = true)
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            val replacement = PythonSourceValue.Binary(PythonSourceValue.Reference("attempts"), "+",
                PythonSourceValue.IntegerLiteral(1))
            proof.controller.replaceExpression(field, replacement)
            runCurrent()
            val request = proof.service.structures.single()
            assertEquals(original, request.source)
            assertEquals(PythonSourceStructureRequest.ReplaceExpression(initial.revision, field.id, replacement), request.request)
            assertTrue(proof.saved.isEmpty())

            val replacementText = "(attempts + 1)"
            val edited = original.replaceRange(field.span.start, field.span.end, replacementText)
            val projected = expressionAnalysis(edited, expression(edited, replacementText), nested = true)
            request.result.complete(PythonSourceStructureResult(true, projected, null,
                PythonSourceTextPatch(field.span, field.sourceText, replacementText)))
            runCurrent()
            assertEquals(edited, proof.state.source)
            assertEquals(projected, proof.state.analysis)
            assertEquals(listOf(edited), proof.saved)
        }
    }

    @Test
    fun `expression copies invalid spans and invalid typing cannot authorize a replacement`() = runTest {
        val original = "attempts = 2 + 3\n"
        withEditor(original) { proof ->
            runCurrent()
            val field = expression(original, "2 + 3")
            val invalidField = field.copy(id = "invalid", span = PythonSourceSpan(0, original.length + 1))
            val initial = expressionAnalysis(original, field).let { current ->
                current.copy(statements = listOf(current.statements.single().copy(expressions = listOf(field, invalidField))))
            }
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            val value = PythonSourceValue.IntegerLiteral(9)
            proof.controller.replaceExpression(field.copy(), value)
            proof.controller.replaceExpression(invalidField, value)
            runCurrent()
            assertTrue(proof.service.structures.isEmpty())
            assertTrue(proof.saved.isEmpty())

            val draft = "attempts = (\n"
            proof.controller.setSource(draft)
            proof.controller.replaceExpression(field, value)
            runCurrent()
            proof.service.analyses.last().result.complete(analysis(draft, valid = false))
            runCurrent()
            proof.controller.replaceExpression(field, value)
            assertTrue(proof.service.structures.isEmpty())
            assertEquals(draft, proof.state.source)
            assertEquals(listOf(draft), proof.saved)
        }
    }

    @Test
    fun `expression service cannot replace an unrelated exact range or overwrite newer typing`() = runTest {
        val original = "attempts = 2 + 3\n"
        withEditor(original) { proof ->
            runCurrent()
            val field = expression(original, "2 + 3")
            val initial = expressionAnalysis(original, field)
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            val value = PythonSourceValue.IntegerLiteral(9)
            proof.controller.replaceExpression(field, value)
            runCurrent()
            val wrong = original.replaceRange(0, "attempts".length, "score")
            proof.service.structures.single().result.complete(PythonSourceStructureResult(true, analysis(wrong), null,
                PythonSourceTextPatch(PythonSourceSpan(0, "attempts".length), "attempts", "score")))
            runCurrent()
            assertEquals(original, proof.state.source)
            assertTrue(proof.saved.isEmpty())

            proof.controller.replaceExpression(field, value)
            runCurrent()
            val pending = proof.service.structures.last()
            val draft = "# new\nattempts = 7\n"
            proof.controller.setSource(draft)
            runCurrent()
            proof.service.analyses.last().result.complete(analysis(draft))
            runCurrent()
            val current = proof.state
            val edited = original.replaceRange(field.span.start, field.span.end, "9")
            pending.result.complete(PythonSourceStructureResult(true, analysis(edited), null,
                PythonSourceTextPatch(field.span, field.sourceText, "9")))
            runCurrent()
            assertEquals(current, proof.state)
            assertEquals(listOf(draft), proof.saved)
        }
    }

    @Test
    fun `nested parameter editing saves only the owned signature range with its new projection`() = runTest {
        val original = "# 🙂 keep\r\ndef battle():\r\n    def reward(points=3):\r\n        return points  # retain\r\n"
        withEditor(original) { proof ->
            runCurrent()
            val field = parameters(original, "points=3")
            val initial = parametersAnalysis(original, field, nested = true)
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            val replacement = listOf(PythonSourceParameter("points", PythonSourceValue.IntegerLiteral(5)))
            proof.controller.replaceParameters(field, replacement)
            runCurrent()
            val request = proof.service.structures.single()
            assertEquals(original, request.source)
            assertEquals(PythonSourceStructureRequest.ReplaceParameters(initial.revision, field.id, replacement), request.request)
            assertTrue(proof.saved.isEmpty())

            val replacementText = "points=5"
            val edited = original.replaceRange(field.span.start, field.span.end, replacementText)
            val projected = parametersAnalysis(edited, parameters(edited, replacementText), nested = true)
            request.result.complete(PythonSourceStructureResult(true, projected, null,
                PythonSourceTextPatch(field.span, field.sourceText, replacementText)))
            runCurrent()
            assertEquals(edited, proof.state.source)
            assertEquals(projected, proof.state.analysis)
            assertEquals(listOf(edited), proof.saved)
        }
    }

    @Test
    fun `empty parameter interior permits adding the first parameter`() = runTest {
        val original = "def reward():\n    return 3\n"
        withEditor(original) { proof ->
            runCurrent()
            val start = original.indexOf('(') + 1
            val field = PythonSourceFunctionParameters("function/parameters", PythonSourceSpan(start, start), "", emptyList())
            val initial = parametersAnalysis(original, field)
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            val values = listOf(PythonSourceParameter("points", PythonSourceValue.IntegerLiteral(3)))
            proof.controller.replaceParameters(field, values)
            runCurrent()
            val edited = original.replaceRange(start, start, "points=3")
            proof.service.structures.single().result.complete(PythonSourceStructureResult(true,
                parametersAnalysis(edited, parameters(edited, "points=3")), null,
                PythonSourceTextPatch(field.span, "", "points=3")))
            runCurrent()
            assertEquals(edited, proof.state.source)
            assertEquals(listOf(edited), proof.saved)
        }
    }

    @Test
    fun `parameter copies invalid spans mismatched text and stale typing cannot authorize edits`() = runTest {
        val original = "def reward(points=3):\n    return points\n"
        withEditor(original) { proof ->
            runCurrent()
            val field = parameters(original, "points=3")
            val invalidField = field.copy(span = PythonSourceSpan(0, original.length + 1))
            val mismatchedField = field.copy(sourceText = "points=99")
            val base = parametersAnalysis(original, field)
            val initial = base.copy(statements = base.statements +
                base.statements.single().copy(id = "invalid", functionParameters = invalidField) +
                base.statements.single().copy(id = "mismatched", functionParameters = mismatchedField))
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            val replacement = listOf(PythonSourceParameter("points", PythonSourceValue.IntegerLiteral(5)))
            proof.controller.replaceParameters(field.copy(), replacement)
            proof.controller.replaceParameters(invalidField, replacement)
            proof.controller.replaceParameters(mismatchedField, replacement)
            runCurrent()
            assertTrue(proof.service.structures.isEmpty())
            assertTrue(proof.saved.isEmpty())

            val draft = "def reward(\n"
            proof.controller.setSource(draft)
            proof.controller.replaceParameters(field, replacement)
            runCurrent()
            proof.service.analyses.last().result.complete(analysis(draft, valid = false))
            runCurrent()
            proof.controller.replaceParameters(field, replacement)
            assertTrue(proof.service.structures.isEmpty())
            assertEquals(draft, proof.state.source)
            assertEquals(listOf(draft), proof.saved)
        }
    }

    @Test
    fun `parameter response cannot alter an unrelated exact range or overwrite newer typing`() = runTest {
        val original = "def reward(points=3):\n    return points\n"
        withEditor(original) { proof ->
            runCurrent()
            val field = parameters(original, "points=3")
            val initial = parametersAnalysis(original, field)
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            val replacement = listOf(PythonSourceParameter("points", PythonSourceValue.IntegerLiteral(5)))
            proof.controller.replaceParameters(field, replacement)
            runCurrent()
            val start = original.indexOf("reward")
            val wrong = original.replaceRange(start, start + "reward".length, "battle")
            proof.service.structures.single().result.complete(PythonSourceStructureResult(true, analysis(wrong), null,
                PythonSourceTextPatch(PythonSourceSpan(start, start + "reward".length), "reward", "battle")))
            runCurrent()
            assertEquals(original, proof.state.source)
            assertTrue(proof.saved.isEmpty())

            proof.controller.replaceParameters(field, replacement)
            runCurrent()
            val pending = proof.service.structures.last()
            val draft = "# newer\ndef reward(points=7):\n    return points\n"
            proof.controller.setSource(draft)
            runCurrent()
            proof.service.analyses.last().result.complete(analysis(draft))
            runCurrent()
            val current = proof.state
            val edited = original.replaceRange(field.span.start, field.span.end, "points=5")
            pending.result.complete(PythonSourceStructureResult(true, analysis(edited), null,
                PythonSourceTextPatch(field.span, field.sourceText, "points=5")))
            runCurrent()
            assertEquals(current, proof.state)
            assertEquals(listOf(draft), proof.saved)
        }
    }

    @Test
    fun `execution group option edit saves only its exact call and preserves the receipt`() = runTest {
        val call = "macro.execution_group('Battle', policy='wait', entry_check=ready)"
        val original = "# 🙂 keep\r\ndef battle():\r\n    with $call as group:\r\n        pass  # retain\r\n"
        withEditor(original) { proof ->
            runCurrent()
            val initial = groupAnalysis(original, call, nested = true)
            val selected = initial.statements.single().blocks.single().statements.single()
            val group = selected.executionGroup!!
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            proof.controller.replaceExecutionGroupOptions(selected, "Recovery", "cancel")
            runCurrent()
            val request = proof.service.structures.single()
            val expectedRequest = PythonSourceStructureRequest.ReplaceExecutionGroupOptions(
                initial.revision, selected.id, "Recovery", "cancel")
            assertEquals(expectedRequest, request.request)
            assertEquals(original, request.source)
            assertTrue(proof.saved.isEmpty())

            val replacement = call.replace("'Battle'", "'Recovery'").replace("'wait'", "'cancel'")
            val edited = original.replaceRange(group.span.start, group.span.end, replacement)
            val patch = PythonSourceTextPatch(group.span, group.sourceText, replacement)
            val projected = groupAnalysis(edited, replacement, nested = true)
            request.result.complete(PythonSourceStructureResult(true, projected, null, patch))
            runCurrent()
            assertEquals(edited, proof.state.source)
            assertEquals(projected, proof.state.analysis)
            assertEquals(patch, proof.state.lastSourcePatch)
            assertEquals(expectedRequest, proof.state.lastStructureRequest)
            assertEquals(listOf(edited), proof.saved)
        }
    }

    @Test
    fun `execution group copies invalid spans stale source and unsupported options cannot authorize editing`() = runTest {
        val call = "macro.execution_group('Battle')"
        val original = "with $call as group:\n    pass\n"
        withEditor(original) { proof ->
            runCurrent()
            val base = groupAnalysis(original, call)
            val selected = base.statements.single()
            val group = selected.executionGroup!!
            val invalid = selected.copy(id = "invalid", executionGroup = group.copy(span = PythonSourceSpan(0, original.length + 1)))
            val mismatch = selected.copy(id = "mismatch", executionGroup = group.copy(sourceText = "wrong call"))
            val unsupported = selected.copy(id = "unsupported", executionGroup = null)
            val initial = base.copy(statements = listOf(selected, invalid, mismatch, unsupported))
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            proof.controller.replaceExecutionGroupOptions(selected.copy(), "Recovery", "cancel")
            proof.controller.replaceExecutionGroupOptions(invalid, "Recovery", "cancel")
            proof.controller.replaceExecutionGroupOptions(mismatch, "Recovery", "cancel")
            proof.controller.replaceExecutionGroupOptions(unsupported, "Recovery", "cancel")
            proof.controller.replaceExecutionGroupOptions(selected, "  ", "cancel")
            proof.controller.replaceExecutionGroupOptions(selected, "Recovery", "suspend")
            runCurrent()
            assertTrue(proof.service.structures.isEmpty())
            assertTrue(proof.saved.isEmpty())
            val draft = "with unfinished(\n"
            proof.controller.setSource(draft)
            proof.controller.replaceExecutionGroupOptions(selected, "Recovery", "cancel")
            runCurrent()
            assertTrue(proof.service.structures.isEmpty())
            assertEquals(draft, proof.state.source)
            assertEquals(listOf(draft), proof.saved)
        }
    }

    @Test
    fun `execution group response cannot alter its body or overwrite newer typing`() = runTest {
        val call = "macro.execution_group('Battle')"
        val original = "with $call as group:\n    macro.report('go')\n"
        withEditor(original) { proof ->
            runCurrent()
            val initial = groupAnalysis(original, call)
            val selected = initial.statements.single()
            val group = selected.executionGroup!!
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            proof.controller.replaceExecutionGroupOptions(selected, "Recovery", "cancel")
            runCurrent()
            val start = original.indexOf("'go'")
            val wrong = original.replaceRange(start, start + 4, "'wrong'")
            proof.service.structures.single().result.complete(PythonSourceStructureResult(true, analysis(wrong), null,
                PythonSourceTextPatch(PythonSourceSpan(start, start + 4), "'go'", "'wrong'")))
            runCurrent()
            assertEquals(original, proof.state.source)
            assertTrue(proof.saved.isEmpty())

            proof.controller.replaceExecutionGroupOptions(selected, "Recovery", "cancel")
            runCurrent()
            val pending = proof.service.structures.last()
            val draft = "# newer\n$original"
            proof.controller.setSource(draft)
            runCurrent()
            proof.service.analyses.last().result.complete(analysis(draft))
            runCurrent()
            val current = proof.state
            val replacement = "macro.execution_group('Recovery', policy='cancel')"
            val edited = original.replaceRange(group.span.start, group.span.end, replacement)
            pending.result.complete(PythonSourceStructureResult(true, groupAnalysis(edited, replacement), null,
                PythonSourceTextPatch(group.span, group.sourceText, replacement)))
            runCurrent()
            assertEquals(current, proof.state)
            assertEquals(listOf(draft), proof.saved)
        }
    }

    @Test
    fun `matched tap replacement captures both coordinates in one authorized call receipt`() = runTest {
        val call = "macro.tap(outer.entry_result['a']['x'], outer.entry_result['a']['y'], duration=0.2)"
        val original = "# 🙂 keep\nwith outer_group:\n    if outer.allowed:\n        $call  # retained\n"
        withEditor(original) { proof ->
            runCurrent()
            val initial = matchedTapAnalysis(original, call)
            val selected = initial.statements.single().blocks.single().statements.single().blocks.single().statements.single()
            val tap = selected.matchedTap!!
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            proof.controller.replaceTapGroupResult(selected, "inner")
            runCurrent()
            val request = proof.service.structures.single()
            val expectedRequest = PythonSourceStructureRequest.ReplaceTapGroupResult(initial.revision, selected.id, "inner")
            assertEquals(expectedRequest, request.request)
            assertEquals(original, request.source)
            assertTrue(proof.saved.isEmpty())

            val replacement = call.replace("outer.entry_result['a']", "inner.entry_result")
            val edited = original.replaceRange(tap.span.start, tap.span.end, replacement)
            val patch = PythonSourceTextPatch(tap.span, tap.sourceText, replacement)
            request.result.complete(PythonSourceStructureResult(true, matchedTapAnalysis(edited, replacement, "inner", null), null, patch))
            runCurrent()
            assertEquals(edited, proof.state.source)
            assertEquals(patch, proof.state.lastSourcePatch)
            assertEquals(expectedRequest, proof.state.lastStructureRequest)
            assertEquals(listOf(edited), proof.saved)
        }
    }

    @Test
    fun `matched tap editing refuses copied statements and unavailable bindings or aliases`() = runTest {
        val call = "macro.tap(outer.entry_result['a']['x'], outer.entry_result['a']['y'])"
        val original = "$call\n"
        withEditor(original) { proof ->
            runCurrent()
            val initial = matchedTapAnalysis(original, call)
            val selected = initial.statements.single().blocks.single().statements.single().blocks.single().statements.single()
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            proof.controller.replaceTapGroupResult(selected.copy(), "inner")
            proof.controller.replaceTapGroupResult(selected, "unknown")
            proof.controller.replaceTapGroupResult(selected, "outer", "missing")
            proof.controller.replaceTapGroupResult(selected, "outer")
            proof.controller.replaceTapGroupResult(selected, "inner", "a")
            runCurrent()
            assertTrue(proof.service.structures.isEmpty())
            assertTrue(proof.saved.isEmpty())
        }
    }

    @Test
    fun `matched tap editing rejects partial coordinate receipts and late results after newer typing`() = runTest {
        val call = "macro.tap(outer.entry_result['a']['x'], outer.entry_result['a']['y'], duration=0.2)"
        val original = "$call\n"
        withEditor(original) { proof ->
            runCurrent()
            val initial = matchedTapAnalysis(original, call)
            val selected = initial.statements.single().blocks.single().statements.single().blocks.single().statements.single()
            val tap = selected.matchedTap!!
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            proof.controller.replaceTapGroupResult(selected, "inner")
            runCurrent()
            val coordinate = "outer.entry_result['a']['x']"
            val start = original.indexOf(coordinate)
            val partial = original.replaceRange(start, start + coordinate.length, "inner.entry_result['x']")
            proof.service.structures.single().result.complete(PythonSourceStructureResult(true, analysis(partial), null,
                PythonSourceTextPatch(PythonSourceSpan(start, start + coordinate.length), coordinate, "inner.entry_result['x']")))
            runCurrent()
            assertEquals(original, proof.state.source)
            assertTrue(proof.saved.isEmpty())

            proof.controller.replaceTapGroupResult(selected, "inner")
            runCurrent()
            val pending = proof.service.structures.last()
            val draft = "# newer\n$original"
            proof.controller.setSource(draft)
            runCurrent()
            proof.service.analyses.last().result.complete(analysis(draft))
            runCurrent()
            val current = proof.state
            val replacement = call.replace("outer.entry_result['a']", "inner.entry_result")
            val edited = original.replaceRange(tap.span.start, tap.span.end, replacement)
            pending.result.complete(PythonSourceStructureResult(true, matchedTapAnalysis(edited, replacement, "inner", null), null,
                PythonSourceTextPatch(tap.span, tap.sourceText, replacement)))
            runCurrent()
            assertEquals(current, proof.state)
            assertEquals(listOf(draft), proof.saved)
        }
    }

    @Test
    fun `break and continue require loop authority from the current block`() = runTest {
        val original = "macro.report('ready')\n"
        withEditor(original) { proof ->
            runCurrent()
            val initial = structuralAnalysis(original)
            proof.service.analyses.single().result.complete(initial)
            runCurrent()
            val root = initial.rootBlock!!
            proof.controller.insertStatement(root, PythonSourceTemplate.Break)
            proof.controller.insertStatement(root, PythonSourceTemplate.Continue)
            runCurrent()
            assertTrue(proof.service.structures.isEmpty())

            proof.controller.setSource("while True:\n    pass\n")
            runCurrent()
            val loop = structuralAnalysis(proof.state.source).let { it.copy(rootBlock = it.rootBlock!!.copy(canBreak = true, canContinue = true)) }
            val loopRoot = loop.rootBlock!!
            proof.service.analyses.last().result.complete(loop)
            runCurrent()
            proof.controller.insertStatement(loopRoot, PythonSourceTemplate.Break)
            runCurrent()
            val request = proof.service.structures.single()
            assertEquals(PythonSourceStructureRequest.Insert(loop.revision, loopRoot.id, null, PythonSourceTemplate.Break),
                request.request)
            request.result.complete(PythonSourceStructureResult(false, loop, "Fixture rejection", null))
            runCurrent()
            proof.controller.insertStatement(loopRoot, PythonSourceTemplate.Continue)
            runCurrent()
            assertEquals(PythonSourceStructureRequest.Insert(loop.revision, loopRoot.id, null, PythonSourceTemplate.Continue),
                proof.service.structures.last().request)
        }
    }

    private suspend fun TestScope.withEditor(source: String, block: suspend (Proof) -> Unit) {
        val proof = Proof(this, source)
        try {
            block(proof)
        } finally {
            proof.controller.close()
            runCurrent()
        }
    }

    private class Proof(scope: CoroutineScope, source: String) {
        val service = ControlledService()
        val saved = mutableListOf<String>()
        val controller = SourceEditorProofController(service, scope, source, saved::add)
        val state: SourceEditorProofState get() = controller.state.value
    }

    private class ControlledService : PythonSourceAnalysisService {
        val analyses = mutableListOf<AnalysisRequest>()
        val patches = mutableListOf<PatchRequest>()
        val structures = mutableListOf<StructureRequest>()

        override suspend fun analyze(source: String): PythonSourceAnalysis {
            val request = AnalysisRequest(source)
            analyses += request
            return request.result.await()
        }

        override suspend fun applyPatch(source: String, patch: PythonSourcePatch): PythonSourcePatchResult {
            val request = PatchRequest(source, patch)
            patches += request
            return request.result.await()
        }

        override suspend fun applyStructure(
            source: String,
            request: PythonSourceStructureRequest,
        ): PythonSourceStructureResult {
            val pending = StructureRequest(source, request)
            structures += pending
            return pending.result.await()
        }
    }

    private data class AnalysisRequest(
        val source: String,
        val result: CompletableDeferred<PythonSourceAnalysis> = CompletableDeferred(),
    )

    private data class PatchRequest(
        val source: String,
        val patch: PythonSourcePatch,
        val result: CompletableDeferred<PythonSourcePatchResult> = CompletableDeferred(),
    )

    private data class StructureRequest(
        val source: String,
        val request: PythonSourceStructureRequest,
        val result: CompletableDeferred<PythonSourceStructureResult> = CompletableDeferred(),
    )

    private fun structuralAnalysis(source: String, nested: Boolean = false): PythonSourceAnalysis {
        val bodyStart = if (nested) source.indexOf("    ").also { require(it >= 0) } else 0
        val step = PythonSourceStatement(
            id = "statement:body:0",
            kind = "Expr",
            title = "Report",
            span = PythonSourceSpan(bodyStart, source.length),
            fields = emptyList(),
            blocks = emptyList(),
            canDelete = true,
            canInsertBefore = true,
        )
        val statements = if (nested) {
            listOf(
                step.copy(
                    id = "statement:0",
                    kind = "FunctionDef",
                    title = "Function battle",
                    span = PythonSourceSpan(0, source.length),
                    blocks = listOf(PythonSourceBlock("body", listOf(step), "statement:0/body", canInsert = true)),
                ),
            )
        } else listOf(step)
        return PythonSourceAnalysis(
            source,
            "revision:$source",
            true,
            emptyList(),
            statements,
            PythonSourceBlock("Program", statements, "statement", canInsert = true),
        )
    }

    private fun literal(source: String, text: String): PythonSourceLiteral {
        val start = source.indexOf(text)
        require(start >= 0)
        return PythonSourceLiteral("literal:$start", "integer", PythonSourceSpan(start, start + text.length), text, text)
    }

    private fun expression(source: String, text: String): PythonSourceExpression {
        val start = source.indexOf(text)
        require(start >= 0)
        return PythonSourceExpression("expression:$start", PythonSourceSpan(start, start + text.length), text,
            PythonSourceValue.Binary(PythonSourceValue.IntegerLiteral(2), "+", PythonSourceValue.IntegerLiteral(3)))
    }

    private fun expressionAnalysis(source: String, field: PythonSourceExpression, nested: Boolean = false): PythonSourceAnalysis {
        val current = analysis(source, nested = nested)
        val statement = current.statements.single()
        val projected = if (nested) statement.copy(blocks = statement.blocks.map { block ->
            block.copy(statements = block.statements.map { it.copy(expressions = listOf(field)) })
        }) else statement.copy(expressions = listOf(field))
        return current.copy(statements = listOf(projected))
    }

    private fun parameters(source: String, text: String): PythonSourceFunctionParameters {
        val start = source.indexOf(text)
        require(start >= 0)
        return PythonSourceFunctionParameters("function/parameters", PythonSourceSpan(start, start + text.length), text,
            listOf(PythonSourceParameter("points", PythonSourceValue.IntegerLiteral(3))))
    }

    private fun parametersAnalysis(source: String, field: PythonSourceFunctionParameters, nested: Boolean = false): PythonSourceAnalysis {
        val current = analysis(source, nested = nested)
        val statement = current.statements.single()
        val projected = if (nested) statement.copy(blocks = statement.blocks.map { block ->
            block.copy(statements = block.statements.map { it.copy(functionParameters = field) })
        }) else statement.copy(functionParameters = field)
        return current.copy(statements = listOf(projected))
    }

    private fun groupAnalysis(source: String, call: String, nested: Boolean = false): PythonSourceAnalysis {
        val start = source.indexOf(call)
        require(start >= 0)
        val group = PythonSourceExecutionGroup("Battle", "wait", PythonSourceSpan(start, start + call.length), call)
        val current = analysis(source, nested = nested)
        val statement = current.statements.single()
        val projected = if (nested) statement.copy(blocks = statement.blocks.map { block ->
            block.copy(statements = block.statements.map { it.copy(kind = "With", executionGroup = group) })
        }) else statement.copy(kind = "With", executionGroup = group)
        return current.copy(statements = listOf(projected))
    }

    private fun matchedTapAnalysis(source: String, call: String, binding: String = "outer", alias: String? = "a"): PythonSourceAnalysis {
        val start = source.indexOf(call)
        require(start >= 0)
        val tap = PythonSourceStatement("statement/0/body/0/body/0", "Expr", "Tap",
            PythonSourceSpan(start, start + call.length), emptyList(), emptyList(),
            matchedTap = PythonSourceMatchedTap(binding, alias, PythonSourceSpan(start, start + call.length), call))
        val matches = listOf(PythonSourceImageResult("outer", "ready", alias = "a"), PythonSourceImageResult("inner", "start"))
        val allowedBody = PythonSourceBlock("Body", listOf(tap), "statement/0/body/0/body", imageResults = matches)
        val allowed = PythonSourceStatement("statement/0/body/0", "If", "if outer.allowed:",
            PythonSourceSpan(0, source.length), emptyList(), listOf(allowedBody))
        val group = PythonSourceStatement("statement/0", "With", "Group", PythonSourceSpan(0, source.length), emptyList(),
            listOf(PythonSourceBlock("Body", listOf(allowed), "statement/0/body")))
        val statements = listOf(group)
        return PythonSourceAnalysis(source, "revision:$source", true, emptyList(), statements,
            PythonSourceBlock("Program", statements, "statement"))
    }

    private fun analysis(
        source: String,
        field: PythonSourceLiteral? = null,
        valid: Boolean = true,
        nested: Boolean = false,
    ): PythonSourceAnalysis {
        val statement = PythonSourceStatement(
            id = "statement:0",
            kind = "Assign",
            title = "Assignment",
            span = PythonSourceSpan(0, source.length),
            fields = listOfNotNull(field),
            blocks = emptyList(),
        )
        val statements = if (nested) {
            listOf(statement.copy(fields = emptyList(), blocks = listOf(PythonSourceBlock("body", listOf(statement)))))
        } else listOf(statement)
        return PythonSourceAnalysis(
            source = source,
            revision = "revision:$source",
            valid = valid,
            diagnostics = if (valid) emptyList() else listOf(PythonSourceDiagnostic("Incomplete condition", 2, 1, null)),
            statements = if (valid) statements else emptyList(),
        )
    }
}
