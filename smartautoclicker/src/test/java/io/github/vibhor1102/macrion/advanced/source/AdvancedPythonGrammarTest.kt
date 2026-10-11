/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import io.github.vibhor1102.macrion.resources.ResourceTestUtils
import org.eclipse.tm4e.core.registry.IGrammarSource
import org.eclipse.tm4e.core.registry.Registry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.Duration

class AdvancedPythonGrammarTest {
    private val root = ResourceTestUtils.findRepositoryRoot()
    private val api = AdvancedPythonApi(File(root, "tools/vscode-macrion/typings/macrion/__init__.pyi").readText())
    private val base = File(root, "smartautoclicker/src/debug/assets/python-editor/python.json").readText()
    private val grammar = Registry().addGrammar(IGrammarSource.fromInputStream(
        macrionPythonGrammar(base, api).byteInputStream(), "python.json", null))

    @Test fun `real TextMate tokenizer identifies API calls and nested Python expressions`() {
        val source = "macro.wait_for(lambda: macro.detect_image('ready'), timeout=5)"
        val tokens = grammar.tokenizeLine(source).tokens
        for (method in listOf("wait_for", "detect_image")) {
            val token = tokens.single { source.indexOf(method) in it.startIndex until it.endIndex }
            assertTrue(token.scopes.toString(), token.scopes.contains("support.function.macrion.python"))
        }
        assertTrue(grammar.tokenizeLine("except macro.GroupCancelled:").tokens.any {
            it.scopes.contains("support.type.macrion.python")
        })
        assertFalse(grammar.tokenizeLine("other.macro.tap(1, 2)").tokens.any {
            it.scopes.contains("support.function.macrion.python")
        })
    }

    @Test fun `API highlighting leaves comments and all string forms intact`() {
        for (source in listOf("# macro.tap(1, 2)", "'macro.tap(1, 2)'", "\"macro.detect_image('ready')\"")) {
            assertFalse(source, grammar.tokenizeLine(source).tokens.any { token -> token.scopes.any { ".macrion." in it } })
        }
        val multiline = grammar.tokenizeLine("\"\"\"documentation", null, Duration.ofSeconds(1))
        val body = grammar.tokenizeLine("macro.tap(1, 2)", multiline.ruleStack, Duration.ofSeconds(1))
        assertFalse(body.tokens.any { token -> token.scopes.any { ".macrion." in it } })
    }
}
