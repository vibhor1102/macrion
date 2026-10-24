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
import io.github.rosemoe.sora.widget.component.EditorAutoCompletion
import kotlinx.serialization.json.*

/** Keep Sora's Python analysis, indentation and bracket handling; add our implicit API. */
internal class AdvancedPythonLanguage(private val python: Language, private val api: AdvancedPythonApi,
    private val intelligence: PythonEditorIntelligence? = null,
    private val resources: () -> List<PythonResource> = { emptyList() }) : Language by python {
    private val analyzer = intelligence?.let { PythonSemanticAnalyzer(python.analyzeManager, it.semantic) } ?: python.analyzeManager
    override fun getAnalyzeManager() = analyzer
    override fun requireAutoComplete(content: ContentReference, position: CharPosition,
        publisher: CompletionPublisher, extraArguments: Bundle) {
        val cursor = api.cursor(content, position.index)
        cursor.resource?.let { argument ->
            resources().filter { it.kind == argument.kind.collection && it.matches(argument.prefix) }
                .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }).forEach { resource ->
                    publisher.addItem(object : SimpleCompletionItem(resource.name,
                        "${argument.kind.label} · ${resource.key}", argument.prefix.length, resource.key) {
                        override fun performCompletion(editor: CodeEditor, text: Content, line: Int, column: Int) {
                            val start = text.indexer.getCharPosition(argument.start)
                            val end = text.indexer.getCharPosition(argument.end)
                            val replacement = resource.key + argument.quote
                            text.replace(start.line, start.column, end.line, end.column, replacement)
                            editor.setSelection(start.line, start.column + replacement.length)
                        }
                    }.kind(CompletionItemKind.Value))
                }
            return
        }
        if (!cursor.inCode) return
        intelligence?.let { service ->
            val source = buildString { for (index in 0 until content.length) append(content[index]) }
            service.complete(source, position.line, position.column)?.let { items ->
                items.forEach(publisher::addItem)
                return
            }
        }
        val prefix = cursor.prefix
        if (prefix == null) {
            python.requireAutoComplete(content, position, publisher, extraArguments)
            return
        }
        api.members.filter { it.name.startsWith(prefix) }.forEach { member ->
            publisher.addItem(object : SimpleCompletionItem(member.name,
                member.signature + if (member.documentation.isEmpty()) "" else "\n${member.documentation}", prefix.length, member.name) {
                override fun performCompletion(editor: CodeEditor, text: Content, line: Int, column: Int) {
                    val edit = member.completion(text.getLineString(line), column, prefix.length)
                    text.replace(line, edit.start, line, edit.end, edit.text)
                    editor.setSelection(line, edit.cursor)
                }
            }.kind(if (member.callable) CompletionItemKind.Method else CompletionItemKind.Class))
        }
    }
}

/** TextMate normally suppresses string completion. Admit only known resource arguments. */
internal class AdvancedPythonAutoCompletion(private val codeEditor: CodeEditor, private val api: AdvancedPythonApi) :
    EditorAutoCompletion(codeEditor) {
    override fun checkNoCompletion(): Boolean =
        api.cursor(codeEditor.text, codeEditor.cursor.left().index).resource == null && super.checkNoCompletion()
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
