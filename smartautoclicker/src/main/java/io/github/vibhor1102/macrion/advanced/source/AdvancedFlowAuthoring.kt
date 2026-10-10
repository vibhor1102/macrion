/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import org.json.JSONObject

/** GUI flow properties are ordinary Python definitions and explicit startup calls. */
internal object AdvancedFlowAuthoring {
    fun create(analysis: PythonSourceAnalysis, label: String, startup: Boolean): String {
        require(analysis.valid && label.isNotBlank() && label.length <= 160)
        // Avoid every existing name, including setup assignments and imported aliases.
        val used = Regex("[A-Za-z_][A-Za-z_0-9]*").findAll(analysis.source).map { it.value }.toSet()
        val name = generateSequence(1) { it + 1 }.map { "flow_$it" }.first { it !in used }
        val title = JSONObject.quote(label)
        return analysis.source + "\n\ndef $name():\n    $title\n    pass\n" +
            if (startup) "\nmacro.start_routine($title, $name)\n" else ""
    }

    fun startupCalls(analysis: PythonSourceAnalysis, function: String): List<PythonSourceStatement> =
        analysis.rootBlock?.statements.orEmpty().filter { statement ->
            statement.title.startsWith("macro.start_routine(") &&
                (statement.expressions.firstOrNull { it.id.endsWith("/argument/1") }?.value as? PythonSourceValue.Reference)?.name == function
        }

    fun setStartup(analysis: PythonSourceAnalysis, unit: AdvancedEditorUnit, enabled: Boolean): String {
        val function = requireNotNull(unit.functionName)
        val calls = startupCalls(analysis, function)
        if (enabled) {
            if (calls.isNotEmpty()) return analysis.source
            require(unit.statement?.functionParameters?.parameters?.all { it.defaultValue != null } == true) {
                "This flow needs inputs. Configure its startup call in Python."
            }
            return analysis.source + "\nmacro.start_routine(${JSONObject.quote(unit.title)}, $function)\n"
        }
        var source = analysis.source
        calls.sortedByDescending { it.span.start }.forEach { call ->
            // Keep surrounding comments and whitespace; pass is a harmless setup placeholder.
            source = source.replaceRange(call.span.start, call.span.end, "pass")
        }
        return source
    }
}
