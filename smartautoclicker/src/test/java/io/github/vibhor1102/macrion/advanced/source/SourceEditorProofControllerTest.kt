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

    private fun literal(source: String, text: String): PythonSourceLiteral {
        val start = source.indexOf(text)
        require(start >= 0)
        return PythonSourceLiteral("literal:$start", "integer", PythonSourceSpan(start, start + text.length), text, text)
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
