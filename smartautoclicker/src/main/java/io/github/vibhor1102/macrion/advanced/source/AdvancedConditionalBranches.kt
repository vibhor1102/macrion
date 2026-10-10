/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

/** Else is authored explicitly for an ordinary Python condition. */
internal fun PythonSourceStatement.addElsePatch(source: String): PythonSourceTextPatch? {
    if (kind != "If") return null
    val condition = this
    if (condition.blocks.any { it.label == "Else" } || condition.blocks.size != 1) return null
    val span = condition.span
    if (span.start !in 0..source.length || span.end !in span.start..source.length) return null
    val lineStart = source.lastIndexOf('\n', (span.start - 1).coerceAtLeast(0)) + 1
    val indent = source.substring(lineStart, span.start).takeWhile { it == ' ' || it == '\t' }
    val end = source.indexOf('\n', span.end).takeIf { it >= 0 } ?: source.length
    return PythonSourceTextPatch(PythonSourceSpan(end, end), "", "\n${indent}else:\n${indent}    pass")
}
