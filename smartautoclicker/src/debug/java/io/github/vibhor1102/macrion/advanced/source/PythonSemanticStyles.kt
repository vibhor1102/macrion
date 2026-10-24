/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.os.Bundle
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager
import io.github.rosemoe.sora.lang.analysis.StyleReceiver
import io.github.rosemoe.sora.lang.analysis.StyleUpdateRange
import io.github.rosemoe.sora.lang.brackets.BracketsProvider
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticsContainer
import io.github.rosemoe.sora.lang.styling.Span
import io.github.rosemoe.sora.lang.styling.Spans
import io.github.rosemoe.sora.lang.styling.Styles
import io.github.rosemoe.sora.lang.styling.TextStyle
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme as Colors
import org.json.JSONArray

internal data class PythonSemanticToken(val start: Int, val end: Int, val color: Int)

/** Versioned overlays retain TextMate's string/comment flags, brackets and folding. */
internal class PythonSemanticStyles {
    @Volatile var lines: Map<Int, List<PythonSemanticToken>> = emptyMap()
        private set

    fun clear() { lines = emptyMap() }
    fun update(data: JSONArray, types: List<String>) {
        val result = mutableMapOf<Int, MutableList<PythonSemanticToken>>()
        var line = 0
        var column = 0
        for (index in 0 until data.length() - 4 step 5) {
            val delta = data.getInt(index)
            line += delta
            column = if (delta == 0) column + data.getInt(index + 1) else data.getInt(index + 1)
            val color = when (types.getOrNull(data.getInt(index + 3))) {
                "class", "type", "enum", "interface", "typeParameter", "struct" -> Colors.IDENTIFIER_NAME
                "function", "method" -> Colors.FUNCTION_NAME
                "parameter", "property", "enumMember" -> Colors.ATTRIBUTE_NAME
                "namespace", "decorator" -> Colors.ANNOTATION
                "variable" -> Colors.IDENTIFIER_VAR
                else -> continue // Lexical keywords, strings and punctuation retain the grammar's colors.
            }
            val length = data.getInt(index + 2)
            if (line >= 0 && column >= 0 && length > 0)
                result.getOrPut(line) { mutableListOf() }.add(PythonSemanticToken(column, column + length, color))
        }
        lines = result.mapValues { it.value.toList() }
    }

    fun merge(line: Int, base: List<Span>): List<Span> {
        val tokens = lines[line]?.takeIf { it.isNotEmpty() } ?: return base
        if (base.isEmpty()) return base
        val boundaries = (base.map { it.column } + tokens.flatMap { listOf(it.start, it.end) }).distinct().sorted()
        var spanIndex = 0
        return boundaries.map { column ->
            while (spanIndex + 1 < base.size && base[spanIndex + 1].column <= column) spanIndex++
            base[spanIndex].copy().apply {
                this.column = column
                tokens.firstOrNull { column >= it.start && column < it.end }?.let {
                    style = (style and TextStyle.FOREGROUND_BITS.inv()) or it.color.toLong()
                }
            }
        }
    }
}

private class SemanticSpans(private val base: Spans, private val semantic: PythonSemanticStyles) : Spans by base {
    override fun read(): Spans.Reader {
        val reader = base.read()
        return object : Spans.Reader {
            private var current: List<Span> = emptyList()
            override fun moveToLine(line: Int) {
                reader.moveToLine(line)
                current = if (line < 0) emptyList() else getSpansOnLine(line)
            }
            override fun getSpanCount() = current.size
            override fun getSpanAt(index: Int) = current[index]
            override fun getSpansOnLine(line: Int) = semantic.merge(line, reader.getSpansOnLine(line))
        }
    }
}

internal class PythonSemanticAnalyzer(private val base: AnalyzeManager, private val semantic: PythonSemanticStyles) : AnalyzeManager by base {
    override fun reset(content: ContentReference, extraArguments: Bundle) { semantic.clear(); base.reset(content, extraArguments) }
    override fun insert(start: CharPosition, end: CharPosition, insertedContent: CharSequence) {
        semantic.clear(); base.insert(start, end, insertedContent)
    }
    override fun delete(start: CharPosition, end: CharPosition, deletedContent: CharSequence) {
        semantic.clear(); base.delete(start, end, deletedContent)
    }
    override fun setReceiver(receiver: StyleReceiver?) {
        base.setReceiver(receiver?.let { target -> object : StyleReceiver {
            private fun wrap(styles: Styles?) {
                styles?.spans?.let { if (it !is SemanticSpans) styles.spans = SemanticSpans(it, semantic) }
            }
            override fun setStyles(source: AnalyzeManager, styles: Styles?) {
                wrap(styles); target.setStyles(this@PythonSemanticAnalyzer, styles)
            }
            override fun setStyles(source: AnalyzeManager, styles: Styles?, action: Runnable?) {
                wrap(styles); target.setStyles(this@PythonSemanticAnalyzer, styles, action)
            }
            override fun updateStyles(source: AnalyzeManager, styles: Styles, range: StyleUpdateRange) {
                wrap(styles); target.updateStyles(this@PythonSemanticAnalyzer, styles, range)
            }
            override fun setDiagnostics(source: AnalyzeManager, diagnostics: DiagnosticsContainer?) =
                target.setDiagnostics(this@PythonSemanticAnalyzer, diagnostics)
            override fun updateBracketProvider(source: AnalyzeManager, provider: BracketsProvider?) =
                target.updateBracketProvider(this@PythonSemanticAnalyzer, provider)
        } })
    }
}
