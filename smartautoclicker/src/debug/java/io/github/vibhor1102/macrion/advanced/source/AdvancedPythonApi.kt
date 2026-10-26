/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

/** Small editor catalog read from the same .pyi contract shipped to Pylance. */
internal class AdvancedPythonApi(stub: String, resourceParameters: String = "{}") {
    val resourceKinds = kotlinx.serialization.json.Json.parseToJsonElement(resourceParameters).let { json ->
        (json as kotlinx.serialization.json.JsonObject).mapValues { (_, value) ->
            val spec = value as kotlinx.serialization.json.JsonObject
            fun field(key: String) = (spec.getValue(key) as kotlinx.serialization.json.JsonPrimitive).content
            PythonResourceKind(field("collection"), field("key"), field("parameter"), field("label"),
                spec["sequence"] == kotlinx.serialization.json.JsonPrimitive(true),
                (spec["additionalParameters"] as? kotlinx.serialization.json.JsonArray)?.map {
                    (it as kotlinx.serialization.json.JsonPrimitive).content
                }?.toSet().orEmpty())
        }
    }
    val members: List<PythonApiMember> = buildList {
        var inMacro = false
        val lines = stub.lines()
        for ((index, line) in lines.withIndex()) {
            if (line.startsWith("class ")) inMacro = line.startsWith("class _Macro:")
            if (!inMacro) continue
            METHOD.matchEntire(line)?.let { match ->
                val name = match.groupValues[1]
                val parameters = splitParameters(match.groupValues[2]).filter { it != "self" }
                    .joinToString(", ") { parameter ->
                        val declaration = parameter.substringBefore('=').substringBefore(':').trim()
                        if ('=' in parameter) "$declaration=${parameter.substringAfter('=').trim()}" else declaration
                    }
                val documentation = lines.getOrNull(index + 1)?.trim()?.takeIf { it.startsWith("\"\"\"") }
                    ?.removeSurrounding("\"\"\"").orEmpty()
                val property = lines.getOrNull(index - 1)?.trim() == "@property"
                val signature = if (property) match.groupValues[3] else "$name($parameters) → ${match.groupValues[3]}"
                add(PythonApiMember(name, signature, !property, documentation))
            }
            ATTRIBUTE.matchEntire(line)?.let { match ->
                val documentation = lines.getOrNull(index + 1)?.trim()?.takeIf { it.startsWith("\"\"\"") }
                    ?.removeSurrounding("\"\"\"").orEmpty()
                add(PythonApiMember(match.groupValues[1], match.groupValues[2], false, documentation))
            }
        }
        // The language service consumes every overload. The compact fallback
        // catalog needs one completion row and one introductory hint per method.
    }.distinctBy { it.name }.sortedBy { it.name }

    /** Only these SDK declaration lines may authorize a typed resource argument. */
    private val resourceDefinitions = buildMap {
        var owner = ""
        stub.lines().forEachIndexed { index, line ->
            if (line.startsWith("class ")) owner = line.substringAfter("class ").substringBefore(':').substringBefore('(')
            val name = METHOD.matchEntire(line)?.groupValues?.get(1) ?: return@forEachIndexed
            val path = when (owner) {
                "_Macro" -> name
                "Screen", "Frame" -> "screen.$name"
                else -> return@forEachIndexed
            }
            resourceKinds[path]?.let { put(index, it) }
        }
    }

    fun resourceAtDefinition(line: Int): PythonResourceKind? = resourceDefinitions[line]

    fun cursor(source: CharSequence, offset: Int): PythonApiCursor {
        val end = offset.coerceIn(0, source.length)
        var index = 0
        var quote: Char? = null
        var triple = false
        var comment = false
        var resource: PythonResourceCursor? = null
        val brackets = mutableListOf<CallFrame>()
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
                            resource = null
                        }
                        char == '\n' && !triple -> { quote = null; resource = null }
                    }
                }
                char == '#' -> comment = true
                char == '\'' || char == '"' -> {
                    quote = char
                    triple = index + 2 < source.length && source[index + 1] == char && source[index + 2] == char
                    val frame = brackets.lastOrNull()
                    val argumentCall = frame?.elements ?: frame?.resourceCall?.takeUnless { it.kind.sequence }
                    val kind = argumentCall?.kind
                    if (!triple && frame != null && kind != null) {
                        val argument = argumentBefore(source, frame, index)
                        val named = (setOf(kind.parameter) + kind.additionalParameters).any {
                            Regex("${Regex.escape(it)}\\s*=\\s*[rRuU]?").matches(argument)
                        }
                        if (frame.elements != null && argument.matches(Regex("[rRuU]?")) ||
                            frame.elements == null && (named || frame.argumentIndex == 0 && argument.matches(Regex("[rRuU]?")))) {
                            resource = PythonResourceCursor(kind, "", index + 1, index + 1, char, argumentCall?.definitionOffset)
                        }
                    }
                    if (triple) index += 2
                }
                char == '(' || char == '[' || char == '{' -> {
                    val parent = brackets.lastOrNull()
                    val argumentCall = parent?.resourceCall?.takeIf { it.kind.sequence }
                    val argument = parent?.let { argumentBefore(source, it, index) }
                    // Only direct list/tuple items in the images argument. Do not
                    // treat nested expressions, dicts or unrelated strings as keys.
                    val elements = argumentCall?.takeIf { char != '{' && parent != null &&
                        (Regex("${it.kind.parameter}\\s*=\\s*").matches(argument.orEmpty()) ||
                            parent.argumentIndex == 0 && argument.isNullOrEmpty()) }
                    val name = if (char == '(') memberBefore(source, index) else null
                    brackets.add(CallFrame(char, name, index + 1, elements = elements,
                        resourceCall = if (char == '(') resourceCallBefore(source, index, name) else null))
                }
                char == ',' -> brackets.lastOrNull()?.let { it.argumentStart = index + 1; it.argumentIndex++ }
                char in ")]}" -> {
                    val expected = when (char) { ')' -> '('; ']' -> '['; else -> '{' }
                    if (brackets.lastOrNull()?.bracket == expected) brackets.removeAt(brackets.lastIndex)
                }
            }
            index++
        }
        val call = brackets.asReversed().firstNotNullOfOrNull { frame -> members.firstOrNull { it.name == frame.name } }
        if (resource != null && quote != null) {
            val prefix = slice(source, resource.start, end)
            if (prefix.any { it == '\\' || it == '\n' || it == '\r' }) resource = null
            else {
                var finish = end
                while (finish < source.length && source[finish] != quote && source[finish] !in "\n\r\\") finish++
                if (finish < source.length && source[finish] == '\\') resource = null
                else resource = resource.copy(prefix = prefix, end = finish + if (finish < source.length && source[finish] == quote) 1 else 0)
            }
        }
        if (quote != null || comment) return PythonApiCursor(null, call, false,
            if (comment) null else resource?.takeIf { it.definitionOffset == null },
            if (comment) null else resource?.takeIf { it.definitionOffset != null })
        val lineStart = (end - 1 downTo 0).firstOrNull { source[it] == '\n' }?.plus(1) ?: 0
        val line = slice(source, lineStart, end)
        val match = MEMBER_PREFIX.find(line)
        var preceding = (match?.range?.first ?: 0) - 1
        while (preceding >= 0 && line[preceding].isWhitespace()) preceding--
        val memberPrefix = match?.takeUnless { preceding >= 0 && line[preceding] == '.' }?.groupValues?.get(1)
        return PythonApiCursor(memberPrefix, call, true)
    }

    /** An arbitrary receiver is only a candidate until ty resolves its method to our SDK. */
    private fun resourceCallBefore(source: CharSequence, end: Int, path: String?): ResourceCall? {
        resourceKinds[path]?.let { return ResourceCall(it) }
        var index = end - 1
        while (index >= 0 && source[index].isWhitespace()) index--
        val nameEnd = index + 1
        while (index >= 0 && identifierPart(source[index])) index--
        val name = slice(source, index + 1, nameEnd)
        while (index >= 0 && source[index].isWhitespace()) index--
        if (name.isEmpty() || index < 0 || source[index] != '.') return null
        val kind = resourceKinds.filterKeys { it.substringAfterLast('.') == name }.values.distinct().singleOrNull() ?: return null
        return ResourceCall(kind, nameEnd - 1)
    }

    private fun memberBefore(source: CharSequence, end: Int): String? {
        var index = end - 1
        fun skipSpace() { while (index >= 0 && source[index].isWhitespace()) index-- }
        skipSpace()
        val nameEnd = index + 1
        while (index >= 0 && identifierPart(source[index])) index--
        val name = slice(source, index + 1, nameEnd)
        if (name.isEmpty()) return null
        skipSpace()
        if (index < 0 || source[index--] != '.') return null
        skipSpace()
        val receiverEnd = index + 1
        while (index >= 0 && identifierPart(source[index])) index--
        val receiver = slice(source, index + 1, receiverEnd)
        val path = if (receiver == "screen") {
            skipSpace()
            if (index < 0 || source[index--] != '.') return null
            skipSpace()
            val macroEnd = index + 1
            while (index >= 0 && identifierPart(source[index])) index--
            if (slice(source, index + 1, macroEnd) != "macro") return null
            "screen.$name"
        } else if (receiver == "macro") name else return null
        skipSpace()
        if (index >= 0 && source[index] == '.') return null
        return path
    }

    private fun argumentBefore(source: CharSequence, frame: CallFrame, end: Int) =
        slice(source, frame.argumentStart, end).replace(Regex("(?m)#.*$"), "").replace("\\\n", "").trim()

    companion object {
        // Sora's TextReference rejects subSequence's exclusive end at length,
        // including empty final slices. Read characters to retain its validator.
        private fun slice(source: CharSequence, start: Int, end: Int) = buildString {
            for (index in start until end) append(source[index])
        }
        private val METHOD = Regex("""    def ([A-Za-z_]\w*)\((.*)\) -> (.*):(?: \.\.\.)?""")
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
    private data class ResourceCall(val kind: PythonResourceKind, val definitionOffset: Int? = null)
    private data class CallFrame(val bracket: Char, val name: String?, var argumentStart: Int, var argumentIndex: Int = 0,
                                val elements: ResourceCall? = null, val resourceCall: ResourceCall? = null)
}

internal data class PythonApiMember(val name: String, val signature: String, val callable: Boolean, val documentation: String = "") {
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
internal data class PythonApiCursor(val prefix: String?, val call: PythonApiMember?, val inCode: Boolean,
    val resource: PythonResourceCursor? = null, val pendingResource: PythonResourceCursor? = null)
internal data class PythonResourceKind(val collection: String, val key: String, val parameter: String, val label: String,
                                       val sequence: Boolean = false, val additionalParameters: Set<String> = emptySet())
internal data class PythonResourceCursor(val kind: PythonResourceKind, val prefix: String, val start: Int, val end: Int,
    val quote: Char, val definitionOffset: Int? = null)
internal data class PythonResource(val kind: String, val key: String, val name: String) {
    fun matches(prefix: String) = key.startsWith(prefix, ignoreCase = true) || name.startsWith(prefix, ignoreCase = true)
}

internal fun pythonResources(draft: io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft) = buildList {
    draft.imageTargets.forEach { add(PythonResource("imageTargets", it.id, it.name)) }
    draft.colorTargets.forEach { add(PythonResource("colorTargets", it.id, it.name)) }
    draft.textTargets.forEach { add(PythonResource("textTargets", it.id, it.name)) }
    draft.numberTargets.forEach { add(PythonResource("numberTargets", it.id, it.name)) }
    draft.gestures.forEach { add(PythonResource("gestures", it.id, it.name)) }
    draft.settings.forEach { add(PythonResource("settings", it.key, it.name)) }
}
