/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import io.github.vibhor1102.macrion.resources.ResourceTestUtils
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PythonResourceResolutionTest {
    private val root = ResourceTestUtils.findRepositoryRoot()
    private val stub = File(root, "tools/vscode-macrion/typings/macrion/__init__.pyi").readText()
    private val api = AdvancedPythonApi(stub, File(root, "tools/vscode-macrion/typings/resource-parameters.json").readText())
    private val sdkUri = "file:///analysis/macrion/__init__.pyi"

    private fun methodLine(owner: String, method: String): Int {
        val lines = stub.lines()
        val start = lines.indexOf("class $owner:")
        check(start >= 0)
        return (start + 1 until lines.size).first { lines[it].startsWith("    def $method(") }
    }

    private fun candidate(method: String) = "picture.$method('Sta".let { api.cursor(it, it.length).pendingResource!! }
    private fun position(line: Int) = JSONObject().put("line", line).put("character", 8)
    private fun location(line: Int, uri: String = sdkUri) = JSONObject().put("uri", uri).put("range",
        JSONObject().put("start", position(line)).put("end", position(line)))

    @Test fun `only SDK methods authorize their matching resource collection`() {
        for ((method, kind) in listOf("find" to "imageTargets", "read_text" to "textTargets", "read_number" to "numberTargets")) {
            val candidate = candidate(method)
            for (owner in listOf("Frame", "Screen")) {
                val resolved = resolvePythonResource(api, sdkUri, JSONArray().put(location(methodLine(owner, method))), candidate)
                assertNotNull("$owner.$method", resolved)
                assertEquals(kind, resolved!!.kind.collection)
                assertNull(resolved.definitionOffset)
                assertEquals(candidate.copy(definitionOffset = null), resolved)
            }
        }
    }

    @Test fun `Location and LocationLink responses resolve the same SDK declaration`() {
        val line = methodLine("Frame", "find")
        val candidate = candidate("find")
        val linked = JSONObject().put("targetUri", sdkUri).put("targetSelectionRange",
            JSONObject().put("start", position(line)).put("end", position(line)))
        assertEquals(candidate.copy(definitionOffset = null), resolvePythonResource(api, sdkUri, location(line), candidate))
        assertEquals(candidate.copy(definitionOffset = null), resolvePythonResource(api, sdkUri, JSONArray().put(linked), candidate))
        assertEquals(candidate.copy(definitionOffset = null), resolvePythonResource(api, "file:/analysis/macrion/__init__.pyi", location(line), candidate))
    }

    @Test fun `unrelated ambiguous missing and malformed definitions never produce resource suggestions`() {
        val line = methodLine("Frame", "find")
        val good = location(line)
        val foreign = location(line, "file:///analysis/custom.py")
        val sameFilenameElsewhere = location(line, "file:///other/macrion/__init__.pyi")
        val wrongKind = location(methodLine("Frame", "read_number"))
        val candidate = candidate("find")
        val invalid: List<Any> = listOf(JSONObject.NULL, JSONArray(), JSONObject(), foreign, sameFilenameElsewhere, wrongKind,
            location(-1), location(line + 1), location(line, "%invalid"), JSONArray().put(good).put(foreign),
            JSONArray().put(good).put(wrongKind), JSONArray().put("invalid"))
        for (result in invalid) assertNull(result.toString(), resolvePythonResource(api, sdkUri, result, candidate))
    }
}
