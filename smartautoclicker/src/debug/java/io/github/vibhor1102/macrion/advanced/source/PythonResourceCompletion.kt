/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import io.github.rosemoe.sora.lang.completion.CompletionItemKind
import io.github.rosemoe.sora.lang.completion.SimpleCompletionItem
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.widget.CodeEditor

/** Resource suggestions use the same document/file freshness contract as native Python completions. */
internal class PythonResourceCompletion(
    private val source: String,
    private val argument: PythonResourceCursor,
    private val resource: PythonResource,
    private val isCurrent: () -> Boolean = { true },
) : SimpleCompletionItem(resource.name, "${argument.kind.label} · ${resource.key}", argument.prefix.length, resource.key) {
    init { kind(CompletionItemKind.Value) }

    override fun performCompletion(editor: CodeEditor, text: Content, line: Int, column: Int) {
        if (!isCurrent() || text.toString() != source || argument.definitionOffset != null ||
            argument.start !in 0..argument.end || argument.end > source.length) return
        val start = text.indexer.getCharPosition(argument.start)
        val end = text.indexer.getCharPosition(argument.end)
        val replacement = resource.key + argument.quote
        text.replace(start.line, start.column, end.line, end.column, replacement)
        editor.setSelection(start.line, start.column + replacement.length)
    }
}
