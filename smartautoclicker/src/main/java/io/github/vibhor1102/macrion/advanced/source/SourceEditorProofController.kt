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
    fun setSource(source: String) {
        if (closed || source == mutableState.value.source) return
        val operation = ++generation
        mutableState.value = SourceEditorProofState(source, isAnalyzing = true)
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
