/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

/** Small editor catalog read from the same .pyi contract shipped to Pylance. */
internal class AdvancedPythonApi(stub: String) {
    val members: List<PythonApiMember> = buildList {
        var inMacro = false
        for (line in stub.lineSequence()) {
            if (line.startsWith("class ")) inMacro = line.startsWith("class _Macro:")
            if (!inMacro) continue
            METHOD.matchEntire(line)?.let { match ->
                val name = match.groupValues[1]
                val parameters = splitParameters(match.groupValues[2]).filter { it != "self" }
                    .joinToString(", ") { parameter ->
                        val declaration = parameter.substringBefore('=').substringBefore(':').trim()
                        if ('=' in parameter) "$declaration=${parameter.substringAfter('=').trim()}" else declaration
                    }
                add(PythonApiMember(name, "$name($parameters) → ${match.groupValues[3]}", true))
            }
            ATTRIBUTE.matchEntire(line)?.let { match ->
                add(PythonApiMember(match.groupValues[1], match.groupValues[2], false))
            }
        }
    }.sortedBy { it.name }

    fun cursor(source: CharSequence, offset: Int): PythonApiCursor {
        val end = offset.coerceIn(0, source.length)
        var index = 0
        var quote: Char? = null
        var triple = false
        var comment = false
        val brackets = mutableListOf<Pair<Char, String?>>()
        while (index < end) {
            val char = source[index]
            when {
                comment -> if (char == '\n') comment = false
                quote != null -> {
                    when {
                        char == '\\' -> { index += 2; continue }
                        char == quote && (!triple || index + 2 < end && source[index + 1] == quote && source[index + 2] == quote) -> {
                            if (triple) index += 2
                            quote = null
                        }
                        char == '\n' && !triple -> quote = null
                    }
                }
                char == '#' -> comment = true
                char == '\'' || char == '"' -> {
                    quote = char
                    triple = index + 2 < end && source[index + 1] == char && source[index + 2] == char
                    if (triple) index += 2
                }
                char == '(' || char == '[' || char == '{' -> brackets.add(char to if (char == '(') memberBefore(source, index) else null)
                char in ")]}" -> {
                    val expected = when (char) { ')' -> '('; ']' -> '['; else -> '{' }
                    if (brackets.lastOrNull()?.first == expected) brackets.removeAt(brackets.lastIndex)
                }
            }
            index++
        }
        val call = brackets.asReversed().firstNotNullOfOrNull { (_, name) -> members.firstOrNull { it.name == name } }
        if (quote != null || comment) return PythonApiCursor(null, call, false)
        val lineStart = (end - 1 downTo 0).firstOrNull { source[it] == '\n' }?.plus(1) ?: 0
        val memberPrefix = MEMBER_PREFIX.find(source.subSequence(lineStart, end))?.groupValues?.get(1)
        return PythonApiCursor(memberPrefix, call, true)
    }

    private fun memberBefore(source: CharSequence, end: Int): String? {
        var index = end - 1
        fun skipSpace() { while (index >= 0 && source[index].isWhitespace()) index-- }
        skipSpace()
        val nameEnd = index + 1
        while (index >= 0 && identifierPart(source[index])) index--
        val name = source.subSequence(index + 1, nameEnd).toString()
        if (name.isEmpty()) return null
        skipSpace()
        if (index < 0 || source[index--] != '.') return null
        skipSpace()
        val receiverEnd = index + 1
        while (index >= 0 && identifierPart(source[index])) index--
        if (source.subSequence(index + 1, receiverEnd).toString() != "macro") return null
        if (index >= 0 && (identifierPart(source[index]) || source[index] == '.')) return null
        return name
    }

    companion object {
        private val METHOD = Regex("""    def ([A-Za-z_]\w*)\((.*)\) -> (.*): \.\.\.""")
        private val ATTRIBUTE = Regex("""    ([A-Za-z_]\w*): (.+)""")
        private val MEMBER_PREFIX = Regex("""(?<![\w.])macro[ \t]*\.[ \t]*([A-Za-z_]\w*|)$""")
        fun identifierPart(char: Char) = char == '_' || char.isLetterOrDigit()
        private fun splitParameters(parameters: String): List<String> {
            val result = mutableListOf<String>()
            var depth = 0
            var start = 0
            parameters.forEachIndexed { index, char ->
                when (char) {
                    '[', '(', '{' -> depth++
                    ']', ')', '}' -> depth--
                    ',' -> if (depth == 0) { result.add(parameters.substring(start, index).trim()); start = index + 1 }
                }
            }
            result.add(parameters.substring(start).trim())
            return result
        }
    }
}

internal data class PythonApiMember(val name: String, val signature: String, val callable: Boolean) {
    fun completion(line: String, column: Int, prefixLength: Int): PythonApiCompletionEdit {
        val start = column - prefixLength
        var end = column
        while (end < line.length && AdvancedPythonApi.identifierPart(line[end])) end++
        val hasParenthesis = line.substring(end).trimStart().startsWith('(')
        val insertCall = callable && !hasParenthesis
        val replacement = name + if (insertCall) "()" else ""
        return PythonApiCompletionEdit(start, end, replacement, start + name.length + if (insertCall) 1 else 0)
    }
}
internal data class PythonApiCompletionEdit(val start: Int, val end: Int, val text: String, val cursor: Int)
internal data class PythonApiCursor(val prefix: String?, val call: PythonApiMember?, val inCode: Boolean)
