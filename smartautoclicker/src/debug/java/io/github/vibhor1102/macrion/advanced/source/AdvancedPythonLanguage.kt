/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.os.Bundle
import io.github.rosemoe.sora.lang.Language
import io.github.rosemoe.sora.lang.completion.CompletionItemKind
import io.github.rosemoe.sora.lang.completion.CompletionPublisher
import io.github.rosemoe.sora.lang.completion.SimpleCompletionItem
import io.github.rosemoe.sora.text.CharPosition
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.widget.CodeEditor
import kotlinx.serialization.json.*

/** Keep Sora's Python analysis, indentation and bracket handling; add our implicit API. */
internal class AdvancedPythonLanguage(private val python: Language, private val api: AdvancedPythonApi) : Language by python {
    override fun requireAutoComplete(content: ContentReference, position: CharPosition,
        publisher: CompletionPublisher, extraArguments: Bundle) {
        val cursor = api.cursor(content, position.index)
        if (!cursor.inCode) return
        val prefix = cursor.prefix
        if (prefix == null) {
            python.requireAutoComplete(content, position, publisher, extraArguments)
            return
        }
        api.members.filter { it.name.startsWith(prefix) }.forEach { member ->
            publisher.addItem(object : SimpleCompletionItem(member.name, member.signature, prefix.length, member.name) {
                override fun performCompletion(editor: CodeEditor, text: Content, line: Int, column: Int) {
                    val edit = member.completion(text.getLineString(line), column, prefix.length)
                    text.replace(line, edit.start, line, edit.end, edit.text)
                    editor.setSelection(line, edit.cursor)
                }
            }.kind(if (member.callable) CompletionItemKind.Method else CompletionItemKind.Class))
        }
    }
}

/** Extend expression rules so strings/comments retain the original Python scopes. */
internal fun macrionPythonGrammar(base: String, api: AdvancedPythonApi): String {
    val grammar = Json.parseToJsonElement(base).jsonObject.toMutableMap()
    val repository = grammar.getValue("repository").jsonObject.toMutableMap()
    val expression = repository.getValue("expression-bare").jsonObject.toMutableMap()
    val rules = listOf(true, false).map { callable ->
        val names = api.members.filter { it.callable == callable }.joinToString("|") { it.name }
        buildJsonObject {
            put("match", "(?<![\\w.])(macro)([ \\t]*\\.[ \\t]*)($names)\\b")
            putJsonObject("captures") {
                putJsonObject("1") { put("name", "variable.language.macrion.python") }
                putJsonObject("2") { put("name", "punctuation.separator.period.python") }
                putJsonObject("3") { put("name", if (callable) "support.function.macrion.python" else "support.type.macrion.python") }
            }
        }
    }
    expression["patterns"] = JsonArray(rules + expression.getValue("patterns").jsonArray)
    repository["expression-bare"] = JsonObject(expression)
    grammar["repository"] = JsonObject(repository)
    return JsonObject(grammar).toString()
}
