/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class SourceEditorProofState(
    val source: String,
    val analysis: PythonSourceAnalysis? = null,
    val isAnalyzing: Boolean = false,
    val isApplying: Boolean = false,
    val message: String? = null,
    /** Receipt for restoring native outline identity after a validated edit. */
    val lastSourcePatch: PythonSourceTextPatch? = null,
    val lastStructureRequest: PythonSourceStructureRequest? = null,
) {
    val canEditStructure: Boolean
        get() = !isAnalyzing && !isApplying && analysis?.valid == true && analysis.source == source
}

/**
 * Main-caller coordinator for the isolated editor proof. There is one authored source;
 * structure is a disposable projection of that source, never a second saved program.
 */
internal class SourceEditorProofController(
    private val service: PythonSourceAnalysisService,
    scope: CoroutineScope,
    initialSource: String,
    private val onSourceSaved: (String) -> Unit,
) {
    private val ownedJob = SupervisorJob(scope.coroutineContext[Job])
    private val ownedScope = CoroutineScope(scope.coroutineContext + ownedJob)
    private val mutableState = MutableStateFlow(SourceEditorProofState(initialSource, isAnalyzing = true))
    val state: StateFlow<SourceEditorProofState> = mutableState.asStateFlow()

    private var generation = 0L
    private var closed = false

    init {
        analyze(initialSource, generation)
    }

    /** Preserve even incomplete or invalid typing exactly and immediately drop old structural authority. */
    fun setSource(
        source: String,
        sourcePatch: PythonSourceTextPatch? = null,
        structureRequest: PythonSourceStructureRequest? = null,
    ) {
        if (closed || source == mutableState.value.source) return
        val original = mutableState.value.source
        val receipt = sourcePatch?.takeIf { patch ->
            patch.span.start >= 0 && patch.span.end >= patch.span.start && patch.span.end <= original.length &&
                original.substring(patch.span.start, patch.span.end) == patch.expectedText &&
                original.replaceRange(patch.span.start, patch.span.end, patch.replacementText) == source
        }
        val operation = ++generation
        mutableState.value = SourceEditorProofState(source, isAnalyzing = true,
            lastSourcePatch = receipt, lastStructureRequest = structureRequest.takeIf { receipt != null })
        persist(source, operation)
        analyze(source, operation)
    }

    fun applyLiteral(field: PythonSourceLiteral, replacementText: String) {
        if (closed) return
        val current = mutableState.value
        val analysis = current.analysis
        if (!current.canEditStructure || analysis == null || !analysis.statements.containsLiteral(field) ||
            field.span.start < 0 || field.span.end < field.span.start || field.span.end > current.source.length ||
            current.source.substring(field.span.start, field.span.end) != field.sourceText
        ) {
            mutableState.value = current.copy(message = "This value is no longer available for structural editing.")
            return
        }

        val operation = ++generation
        val source = current.source
        val expectedSource = source.replaceRange(field.span.start, field.span.end, replacementText)
        val patch = PythonSourcePatch(
            revision = analysis.revision,
            fieldId = field.id,
            span = field.span,
            expectedText = field.sourceText,
            replacementText = replacementText,
        )
        mutableState.value = current.copy(isApplying = true, message = null)
        ownedScope.launch {
            try {
                val result = service.applyPatch(source, patch)
                if (!isCurrent(operation, source)) return@launch
                if (!result.applied || !result.analysis.valid || result.analysis.source != expectedSource) {
                    mutableState.value = mutableState.value.copy(
                        isApplying = false,
                        message = result.rejection ?: "The change could not produce a valid source revision.",
                    )
                    return@launch
                }

                mutableState.value = SourceEditorProofState(
                    source = result.analysis.source,
                    analysis = result.analysis,
                    message = "Updated the selected literal in the Python source.",
                    lastSourcePatch = PythonSourceTextPatch(field.span, field.sourceText, replacementText),
                )
                persist(result.analysis.source, operation)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (isCurrent(operation, source)) {
                    mutableState.value = mutableState.value.copy(
                        isApplying = false,
                        message = "Unable to apply this change: ${error.message ?: error.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    fun insertStatement(
        block: PythonSourceBlock,
        template: PythonSourceTemplate,
        beforeStatementId: String? = null,
    ) {
        if (closed) return
        val current = mutableState.value
        val analysis = current.analysis
        val before = beforeStatementId?.let { id -> block.statements.singleOrNull { it.id == id } }
        if (!current.canEditStructure || analysis == null || !analysis.containsBlock(block) || !block.canInsert ||
            block.id.isEmpty() || (beforeStatementId != null && (before == null || !before.canInsertBefore))
        ) {
            mutableState.value = current.copy(
                message = "This location is no longer available for structural editing.",
            )
            return
        }
        if (template is PythonSourceTemplate.TapGroupResult &&
            block.imageResults.none { it.binding == template.binding }
        ) {
            mutableState.value = current.copy(message = "This fresh group result is not available here.")
            return
        }
        if ((template == PythonSourceTemplate.Break && !block.canBreak) ||
            (template == PythonSourceTemplate.Continue && !block.canContinue)
        ) {
            mutableState.value = current.copy(message = "This loop control is not available here.")
            return
        }
        applyStructure(
            current,
            PythonSourceStructureRequest.Insert(analysis.revision, block.id, beforeStatementId, template),
            "Inserted a step into the Python source.",
        )
    }

    fun replaceExpression(field: PythonSourceExpression, value: PythonSourceValue) {
        if (closed) return
        val current = mutableState.value
        val analysis = current.analysis
        if (!current.canEditStructure || analysis == null || !analysis.statements.containsExpression(field) ||
            field.id.isEmpty() || field.span.start < 0 || field.span.end < field.span.start ||
            field.span.end > current.source.length ||
            current.source.substring(field.span.start, field.span.end) != field.sourceText
        ) {
            mutableState.value = current.copy(message = "This expression is no longer available for structural editing.")
            return
        }
        applyStructure(
            current,
            PythonSourceStructureRequest.ReplaceExpression(analysis.revision, field.id, value),
            "Updated the selected expression in the Python source.",
            expectedSpan = field.span,
            expectedText = field.sourceText,
        )
    }

    fun replaceParameters(field: PythonSourceFunctionParameters, parameters: List<PythonSourceParameter>) {
        if (closed) return
        val current = mutableState.value
        val analysis = current.analysis
        if (!current.canEditStructure || analysis == null || !analysis.statements.containsParameters(field) ||
            field.id.isEmpty() || field.span.start < 0 || field.span.end < field.span.start ||
            field.span.end > current.source.length ||
            current.source.substring(field.span.start, field.span.end) != field.sourceText
        ) {
            mutableState.value = current.copy(message = "These function parameters are no longer available for structural editing.")
            return
        }
        applyStructure(
            current,
            PythonSourceStructureRequest.ReplaceParameters(analysis.revision, field.id, parameters),
            "Updated the function parameters in the Python source.",
            expectedSpan = field.span,
            expectedText = field.sourceText,
        )
    }

    fun replaceExecutionGroupOptions(statement: PythonSourceStatement, name: String, policy: String) {
        if (closed) return
        val current = mutableState.value
        val analysis = current.analysis
        val group = statement.executionGroup
        if (!current.canEditStructure || analysis == null || !analysis.statements.containsStatement(statement) ||
            statement.id.isEmpty() || group == null || group.span.start < 0 || group.span.end < group.span.start ||
            group.span.end > current.source.length ||
            current.source.substring(group.span.start, group.span.end) != group.sourceText
        ) {
            mutableState.value = current.copy(message = "This execution group is no longer available for structural editing.")
            return
        }
        if (name.isBlank() || policy !in listOf("wait", "cancel", "concurrent")) {
            mutableState.value = current.copy(message = "Enter a group name and choose Wait, Cancel, or Concurrent.")
            return
        }
        applyStructure(current,
            PythonSourceStructureRequest.ReplaceExecutionGroupOptions(analysis.revision, statement.id, name, policy),
            "Updated the execution group in the Python source.",
            expectedSpan = group.span,
            expectedText = group.sourceText)
    }

    fun replaceTapGroupResult(statement: PythonSourceStatement, binding: String, alias: String? = null) {
        if (closed) return
        val current = mutableState.value
        val analysis = current.analysis
        val tap = statement.matchedTap
        val block = analysis?.blockContaining(statement)
        if (!current.canEditStructure || analysis == null || block == null || statement.id.isEmpty() ||
            tap == null || tap.span.start < 0 || tap.span.end < tap.span.start || tap.span.end > current.source.length ||
            current.source.substring(tap.span.start, tap.span.end) != tap.sourceText
        ) {
            mutableState.value = current.copy(message = "This matched tap is no longer available for structural editing.")
            return
        }
        if (block.imageResults.none { it.binding == tap.binding && it.alias == tap.alias } ||
            block.imageResults.none { it.binding == binding && it.alias == alias }
        ) {
            mutableState.value = current.copy(message = "This fresh group result is not available here.")
            return
        }
        applyStructure(current,
            PythonSourceStructureRequest.ReplaceTapGroupResult(analysis.revision, statement.id, binding, alias),
            "Updated the matched tap in the Python source.",
            expectedSpan = tap.span,
            expectedText = tap.sourceText)
    }

    fun deleteStatement(statement: PythonSourceStatement) {
        if (closed) return
        val current = mutableState.value
        val analysis = current.analysis
        if (!current.canEditStructure || analysis == null || !analysis.statements.containsStatement(statement) ||
            !statement.canDelete || statement.id.isEmpty()
        ) {
            mutableState.value = current.copy(
                message = "This step is no longer available for structural editing.",
            )
            return
        }
        applyStructure(
            current,
            PythonSourceStructureRequest.Delete(analysis.revision, statement.id),
            "Deleted the selected step from the Python source.",
        )
    }

    fun renameStatement(statement: PythonSourceStatement, name: String) {
        if (closed) return
        val current = mutableState.value
        val analysis = current.analysis
        if (!current.canEditStructure || analysis == null || !statement.canRename ||
            !analysis.statements.containsStatement(statement)) return
        applyStructure(current, PythonSourceStructureRequest.Rename(analysis.revision, statement.id, name),
            "Updated the step name.")
    }

    fun moveStatement(statement: PythonSourceStatement, direction: Int) {
        if (closed) return
        val current = mutableState.value
        val analysis = current.analysis
        if (!current.canEditStructure || analysis == null || direction !in listOf(-1, 1) ||
            !analysis.statements.containsStatement(statement)
        ) {
            mutableState.value = current.copy(message = "This step is no longer available for movement.")
            return
        }
        applyStructure(current, PythonSourceStructureRequest.Move(analysis.revision, statement.id, direction),
            "Moved the selected step in the Python source.")
    }

    private fun applyStructure(
        current: SourceEditorProofState,
        request: PythonSourceStructureRequest,
        successMessage: String,
        expectedSpan: PythonSourceSpan? = null,
        expectedText: String? = null,
    ) {
        val operation = ++generation
        val source = current.source
        mutableState.value = current.copy(isApplying = true, message = null)
        ownedScope.launch {
            try {
                val result = service.applyStructure(source, request)
                if (!isCurrent(operation, source)) return@launch
                if (!result.applied || !result.analysis.valid || !result.hasExactSourcePatch(source) ||
                    (expectedSpan != null && (result.sourcePatch?.span != expectedSpan ||
                        result.sourcePatch?.expectedText != expectedText))
                ) {
                    mutableState.value = mutableState.value.copy(
                        isApplying = false,
                        message = result.rejection ?: "The change did not return one valid, exact source edit.",
                    )
                    return@launch
                }
                mutableState.value = SourceEditorProofState(
                    source = result.analysis.source,
                    analysis = result.analysis,
                    message = successMessage,
                    lastSourcePatch = result.sourcePatch,
                    lastStructureRequest = request,
                )
                persist(result.analysis.source, operation)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (isCurrent(operation, source)) {
                    mutableState.value = mutableState.value.copy(
                        isApplying = false,
                        message = "Unable to apply this change: ${error.message ?: error.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    /** Cancel only this controller's work; the caller may own other controllers or UI work. */
    fun close() {
        if (closed) return
        closed = true
        ++generation
        ownedScope.cancel()
        mutableState.value = mutableState.value.copy(analysis = null, isAnalyzing = false, isApplying = false)
    }

    private fun analyze(source: String, operation: Long) {
        ownedScope.launch {
            try {
                val analysis = service.analyze(source)
                // Native parsing need not stop when its coroutine is cancelled. Token/source guards
                // also reject late results after newer typing, successful patches, or closing.
                if (!isCurrent(operation, source)) return@launch
                mutableState.value = if (analysis.source == source) {
                    mutableState.value.copy(analysis = analysis, isAnalyzing = false)
                } else {
                    mutableState.value.copy(
                        analysis = null,
                        isAnalyzing = false,
                        message = "Analysis returned a different source revision.",
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (isCurrent(operation, source)) {
                    mutableState.value = mutableState.value.copy(
                        analysis = null,
                        isAnalyzing = false,
                        message = "Unable to analyze this draft: ${error.message ?: error.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    private fun persist(source: String, operation: Long) {
        try {
            onSourceSaved(source)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (isCurrent(operation, source)) {
                mutableState.value = mutableState.value.copy(
                    message = "Unable to save this draft: ${error.message ?: error.javaClass.simpleName}",
                )
            }
        }
    }

    private fun isCurrent(operation: Long, source: String): Boolean =
        !closed && generation == operation && mutableState.value.source == source
}

private fun List<PythonSourceStatement>.containsLiteral(field: PythonSourceLiteral): Boolean = any { statement ->
    field in statement.fields || statement.blocks.any { it.statements.containsLiteral(field) }
}

private fun List<PythonSourceStatement>.containsExpression(field: PythonSourceExpression): Boolean = any { statement ->
    statement.expressions.any { it === field } || statement.blocks.any { it.statements.containsExpression(field) }
}

private fun List<PythonSourceStatement>.containsParameters(field: PythonSourceFunctionParameters): Boolean = any { statement ->
    statement.functionParameters === field || statement.blocks.any { it.statements.containsParameters(field) }
}

private fun PythonSourceAnalysis.containsBlock(block: PythonSourceBlock): Boolean =
    rootBlock === block || statements.containsBlock(block)

private fun List<PythonSourceStatement>.containsBlock(block: PythonSourceBlock): Boolean = any { statement ->
    statement.blocks.any { it === block || it.statements.containsBlock(block) }
}

private fun List<PythonSourceStatement>.containsStatement(selected: PythonSourceStatement): Boolean = any { statement ->
    statement === selected || statement.blocks.any { it.statements.containsStatement(selected) }
}

private fun PythonSourceAnalysis.blockContaining(selected: PythonSourceStatement): PythonSourceBlock? {
    fun find(block: PythonSourceBlock): PythonSourceBlock? {
        if (block.statements.any { it === selected }) return block
        return block.statements.firstNotNullOfOrNull { statement -> statement.blocks.firstNotNullOfOrNull(::find) }
    }
    return rootBlock?.let(::find) ?: statements.firstNotNullOfOrNull { statement ->
        statement.blocks.firstNotNullOfOrNull(::find)
    }
}

private fun PythonSourceStructureResult.hasExactSourcePatch(source: String): Boolean {
    val patch = sourcePatch ?: return false
    val span = patch.span
    if (span.start < 0 || span.end < span.start || span.end > source.length) return false
    if (source.substring(span.start, span.end) != patch.expectedText) return false
    return source.replaceRange(span.start, span.end, patch.replacementText) == analysis.source
}
