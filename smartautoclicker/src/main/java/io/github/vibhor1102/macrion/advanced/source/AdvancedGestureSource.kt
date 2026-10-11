/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.withRecordedGesture
import org.json.JSONObject

/** Only recognized literal calls are extracted. Handwritten expressions/comments remain exact. */
internal fun AdvancedMacroDraft.extractGestureResources(analysis: PythonSourceAnalysis?): AdvancedMacroDraft {
    if (analysis?.valid != true || analysis.source != source) return this
    fun all(statements: List<PythonSourceStatement>): List<PythonSourceStatement> = statements.flatMap { statement ->
        listOf(statement) + statement.blocks.flatMap { all(it.statements) }
    }
    var result = this
    val changes = all(analysis.statements).filter { it.gesture?.resourceId == null && it.gesture != null }
        .sortedByDescending { requireNotNull(it.gesture).span.start }
    for (statement in changes) {
        val literal = requireNotNull(statement.gesture)
        val (owned, gesture) = result.withRecordedGesture(literal.strokes, statement.name?.takeIf { it.isNotBlank() } ?: "Gesture")
        result = owned.copy(source = owned.source.replaceRange(literal.span.start, literal.span.end, "macro.gesture(${JSONObject.quote(gesture.id)})"))
    }
    return result
}
