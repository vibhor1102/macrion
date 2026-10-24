/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import io.github.rosemoe.sora.lang.completion.CompletionItemKind
import io.github.rosemoe.sora.lang.completion.SimpleCompletionItem
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.widget.CodeEditor
import org.json.JSONObject

/** Apply the server's replacement range and auto-import edits as one undoable edit. */
internal class PythonLanguageCompletion(
    private val source: String,
    private val item: JSONObject,
    private val line: Int,
    private val column: Int,
    api: AdvancedPythonApi,
    macroMember: Boolean = false,
    private val isCurrent: () -> Boolean = { true },
) : SimpleCompletionItem(item.getString("label"), description(item, api, macroMember), 0, item.getString("label")) {
    init {
        kind(when (item.optInt("kind")) {
            2 -> CompletionItemKind.Method
            3 -> CompletionItemKind.Function
            7 -> CompletionItemKind.Class
            9 -> CompletionItemKind.Module
            else -> CompletionItemKind.Variable
        })
    }

    override fun performCompletion(editor: CodeEditor, text: Content, line: Int, column: Int) {
        if (!isCurrent() || text.toString() != source) return // Includes a different file with identical text.
        val planned = runCatching { plan() }.getOrNull() ?: return
        text.beginBatchEdit()
        try {
            for (replacement in planned.first) {
                val left = text.indexer.getCharPosition(replacement.start)
                val right = text.indexer.getCharPosition(replacement.end)
                text.replace(left.line, left.column, right.line, right.column, replacement.text)
            }
        } finally { text.endBatchEdit() }
        val selection = text.indexer.getCharPosition(planned.second)
        editor.setSelection(selection.line, selection.column)
    }

    private fun plan(): Pair<List<PythonSourceEdit>, Int>? {
        val edit = item.optJSONObject("textEdit")
        val range = edit?.optJSONObject("replace") ?: edit?.optJSONObject("range")
        val cursor = pythonOffset(source, JSONObject().put("line", this.line).put("character", this.column))
        var start = range?.let { pythonOffset(source, it.getJSONObject("start")) } ?: cursor
        val end = range?.let { pythonOffset(source, it.getJSONObject("end")) } ?: cursor
        if (range == null) while (start > 0 && AdvancedPythonApi.identifierPart(source[start - 1])) start--
        var insertion = edit?.optString("newText") ?: item.optString("insertText", item.getString("label"))
        // Snippets are not advertised; never expose raw placeholder syntax if a server violates that contract.
        if (item.optInt("insertTextFormat", 1) == 2) return null
        var caret = start + insertion.length
        if (item.optInt("kind") in setOf(2, 3, 4) && insertion.matches(Regex("[A-Za-z_]\\w*")) &&
            !source.substring(end).trimStart().startsWith('(')) {
            insertion += "()"
            caret++
        }
        val edits = mutableListOf(PythonSourceEdit(start, end, insertion))
        item.optJSONArray("additionalTextEdits")?.let { additional ->
            for (index in 0 until additional.length()) {
                val extra = additional.getJSONObject(index)
                val extraRange = extra.getJSONObject("range")
                val extraStart = pythonOffset(source, extraRange.getJSONObject("start"))
                val extraEnd = pythonOffset(source, extraRange.getJSONObject("end"))
                val extraText = extra.getString("newText")
                edits.add(PythonSourceEdit(extraStart, extraEnd, extraText))
                if (extraEnd <= start) caret += extraText.length - (extraEnd - extraStart)
            }
        }
        val ordered = edits.sortedByDescending { it.start }
        require(ordered.all { it.start in 0..it.end && it.end <= source.length } &&
            ordered.zipWithNext().all { (higher, lower) -> lower.end <= higher.start }) { "Overlapping Python completion edits" }
        return ordered to caret
    }

    private data class PythonSourceEdit(val start: Int, val end: Int, val text: String)
    companion object {
        private fun description(item: JSONObject, api: AdvancedPythonApi, macroMember: Boolean): String {
            val member = if (macroMember) api.members.firstOrNull { it.name == item.getString("label") } else null
            return member?.let { it.signature + if (it.documentation.isEmpty()) "" else "\n${it.documentation}" }
                ?: item.optString("detail").ifBlank { item.optJSONObject("labelDetails")?.optString("detail").orEmpty() }
        }
    }
}
