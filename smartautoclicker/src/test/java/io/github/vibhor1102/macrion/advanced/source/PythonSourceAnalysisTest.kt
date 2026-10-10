/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.source

import android.app.Application
import io.github.vibhor1102.macrion.resources.ResourceTestUtils
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Runs trusted parser tests against CPython, without executing any authored macro source. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class PythonSourceAnalysisTest {

    @Test
    fun `CPython analysis and source edits preserve authored source and reject unsafe edits`() {
        val repository = ResourceTestUtils.findRepositoryRoot()
        val suite = File(repository, "core/advanced/runtime/src/test/python/test_macrion_source_analysis.py")
        assertTrue("The trusted CPython test suite is missing: $suite", suite.isFile)

        // A file avoids filling a subprocess pipe before waitFor completes. Isolated mode prevents
        // user PYTHONPATH/site customizations from changing which trusted parser is under test.
        val outputFile = File.createTempFile("macrion-source-analysis-", ".log")
        try {
            val process = ProcessBuilder("python3.14", "-I", suite.absolutePath)
                .directory(repository)
                .redirectErrorStream(true)
                .redirectOutput(outputFile)
                .start()
            val completed = process.waitFor(45, TimeUnit.SECONDS)
            if (!completed) {
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
            }

            val output = outputFile.readText()
            assertTrue("Trusted source-analysis tests exceeded 45 seconds:\n$output", completed)
            assertEquals("CPython source-analysis tests failed:\n$output", 0, process.exitValue())
            assertTrue("Tests must use the shipped Python 3.14 grammar:\n$output", output.contains("CPython 3.14"))
            val testCount = Regex("Ran (\\d+) tests?").find(output)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            assertTrue("Expected the full source-analysis risk suite, found $testCount tests:\n$output", testCount >= 185)
            assertTrue("CPython test suite did not report success:\n$output", Regex("(?m)^OK$").containsMatchIn(output))
        } finally {
            outputFile.delete()
        }
    }

    @Test
    fun `JSON analysis projects insertion capabilities without duplicating root statements`() = runTest {
        val source = "def battle():\n    pass\n"
        val child = statementJson("statement:0/body:0", "Pass", "Empty step", source.length)
            .put("can_delete", true).put("can_insert_before", true)
        val body = JSONObject().put("id", "statement:0/body").put("label", "body")
            .put("can_insert", false).put("insert_rejection", "Inline suite")
            .put("statements", JSONArray().put(child))
        val statement = statementJson("statement:0", "FunctionDef", "Function battle", source.length)
            .put("can_delete", false).put("delete_rejection", "Readonly statement")
            .put("can_insert_before", false).put("insert_before_rejection", "Shared source line")
            .put("blocks", JSONArray().put(body))
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            calls++
            assertEquals("analyze_source", function)
            assertEquals(listOf(source), arguments)
            analysisJson(source).put("statements", JSONArray().put(statement)).toString()
        }, UnconfinedTestDispatcher(testScheduler))

        val analysis = analyzer.analyze(source)
        assertEquals(1, calls)
        val root = analysis.rootBlock!!
        assertEquals("statement", root.id)
        assertTrue(root.canInsert)
        assertSame(analysis.statements, root.statements)
        assertSame(analysis.statements.single(), root.statements.single())
        val projected = root.statements.single()
        assertFalse(projected.canDelete)
        assertEquals("Readonly statement", projected.deleteRejection)
        assertFalse(projected.canInsertBefore)
        assertEquals("Shared source line", projected.insertBeforeRejection)
        assertFalse(projected.blocks.single().canInsert)
        assertEquals("Inline suite", projected.blocks.single().insertRejection)
        assertTrue(projected.blocks.single().statements.single().canDelete)
    }

    @Test
    fun `execution group projection and option transport retain exact call authority`() = runTest {
        val call = "macro.execution_group('Battle', entry_check=ready)"
        val source = "with $call as group:\n    pass  # retained\n"
        val start = source.indexOf(call)
        val groupJson = JSONObject().put("name", "Battle").put("policy", "wait")
            .put("span", JSONObject().put("start", start).put("end", start + call.length))
            .put("source_text", call)
        val requests = mutableListOf<JSONObject>()
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            if (function == "analyze_source") {
                analysisJson(source).put("statements", JSONArray().put(
                    statementJson("statement/0", "With", "Battle", source.length)
                        .put("execution_group", groupJson))).toString()
            } else {
                assertEquals("apply_structure", function)
                assertEquals(source, arguments.first())
                requests += JSONObject(arguments.last())
                JSONObject().put("applied", false).put("analysis", analysisJson(source))
                    .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
            }
        }, UnconfinedTestDispatcher(testScheduler))
        val projected = analyzer.analyze(source).statements.single()
        assertEquals(PythonSourceExecutionGroup("Battle", "wait", PythonSourceSpan(start, start + call.length), call),
            projected.executionGroup)
        val name = "Popup ' 🙂\nrecovery"
        analyzer.applyStructure(source,
            PythonSourceStructureRequest.ReplaceExecutionGroupOptions("captured", projected.id, name, "cancel"))
        val request = requests.single()
        assertEquals(setOf("revision", "operation", "statement_id", "name", "policy"), request.keys().asSequence().toSet())
        assertEquals("captured", request.getString("revision"))
        assertEquals("replace_execution_group_options", request.getString("operation"))
        assertEquals("statement/0", request.getString("statement_id"))
        assertEquals(name, request.getString("name"))
        assertEquals("cancel", request.getString("policy"))
    }

    @Test
    fun `value execution group transport keeps optional conditions and helper arguments as data`() = runTest {
        val conditions = listOf<PythonSourceValue?>(null, PythonSourceValue.NoneLiteral, PythonSourceValue.TextCheck("start"),
            PythonSourceValue.FunctionCall("ready", listOf(PythonSourceArgument(PythonSourceValue.Setting("points")),
                PythonSourceArgument(PythonSourceValue.IntegerLiteral(2), "limit"))))
        val templates = mutableListOf<JSONObject>()
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            templates += JSONObject(arguments.last()).getJSONObject("template")
            JSONObject().put("applied", false).put("analysis", analysisJson(""))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        conditions.forEach { analyzer.applyStructure("", PythonSourceStructureRequest.Insert("revision", "statement", null,
            PythonSourceTemplate.ValueExecutionGroup("Ready ' 🙂", "concurrent", it))) }
        templates.forEach { template ->
            assertEquals(setOf("kind", "label", "policy", "condition"), template.keys().asSequence().toSet())
            assertEquals("value_execution_group", template.getString("kind"))
            assertEquals("Ready ' 🙂", template.getString("label"))
            assertEquals("concurrent", template.getString("policy"))
        }
        assertTrue(templates[0].isNull("condition"))
        assertEquals("none", templates[1].getJSONObject("condition").getString("kind"))
        assertEquals("text_check", templates[2].getJSONObject("condition").getString("kind"))
        val helper = templates[3].getJSONObject("condition")
        assertEquals("function_call", helper.getString("kind"))
        assertEquals("ready", helper.getString("name"))
        assertEquals("points", helper.getJSONArray("arguments").getJSONObject(0).getJSONObject("value").getString("key"))
        assertEquals("limit", helper.getJSONArray("arguments").getJSONObject(1).getString("name"))
    }

    @Test
    fun `matched tap projection and replacement transport address one whole call atomically`() = runTest {
        val call = "macro.tap(group.entry_result['x'], group.entry_result['y'], duration=0.2)"
        val source = "$call\n"
        val tapJson = JSONObject().put("binding", "group").put("alias", JSONObject.NULL)
            .put("span", JSONObject().put("start", 0).put("end", call.length)).put("source_text", call)
        val requests = mutableListOf<JSONObject>()
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            if (function == "analyze_source") {
                analysisJson(source).put("statements", JSONArray().put(
                    statementJson("statement/0", "Expr", "Tap", source.length).put("matched_tap", tapJson))).toString()
            } else {
                assertEquals("apply_structure", function)
                assertEquals(source, arguments.first())
                requests += JSONObject(arguments.last())
                JSONObject().put("applied", false).put("analysis", analysisJson(source))
                    .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
            }
        }, UnconfinedTestDispatcher(testScheduler))
        val selected = analyzer.analyze(source).statements.single()
        assertEquals(PythonSourceMatchedTap("group", null, PythonSourceSpan(0, call.length), call), selected.matchedTap)
        analyzer.applyStructure(source, PythonSourceStructureRequest.ReplaceTapGroupResult("captured", selected.id, "other", "button ' 🙂"))
        analyzer.applyStructure(source, PythonSourceStructureRequest.ReplaceTapGroupResult("captured", selected.id, "other"))
        requests.forEach { request ->
            assertEquals(setOf("revision", "operation", "statement_id", "binding", "alias"), request.keys().asSequence().toSet())
            assertEquals("captured", request.getString("revision"))
            assertEquals("replace_tap_group_result", request.getString("operation"))
            assertEquals("statement/0", request.getString("statement_id"))
            assertEquals("other", request.getString("binding"))
        }
        assertEquals("button ' 🙂", requests[0].getString("alias"))
        assertTrue(requests[1].isNull("alias"))
    }

    @Test
    fun `sibling move transport sends exact revision direction and atomic receipt`() = runTest {
        val source = "# 😀 outside\r\nmacro.report('First')\r\nmacro.sleep(1)\r\n"
        val first = "macro.report('First')"
        val second = "macro.sleep(1)"
        val expected = "$first\r\n$second"
        val replacement = "$second\r\n$first"
        val offset = source.indexOf(first)
        val changed = source.replaceRange(offset, offset + expected.length, replacement)
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            calls++
            assertEquals("apply_structure", function)
            assertEquals(source, arguments.first())
            val request = JSONObject(arguments.last())
            assertEquals(setOf("revision", "operation", "statement_id", "direction"), request.keys().asSequence().toSet())
            assertEquals("captured-revision", request.getString("revision"))
            assertEquals("move", request.getString("operation"))
            assertEquals("statement/0", request.getString("statement_id"))
            assertEquals(1, request.getInt("direction"))
            JSONObject().put("applied", true).put("analysis", analysisJson(changed))
                .put("rejection", JSONObject.NULL).put("source_patch", JSONObject()
                    .put("span", JSONObject().put("start", offset).put("end", offset + expected.length))
                    .put("expected_text", expected).put("replacement_text", replacement)).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        val result = analyzer.applyStructure(source, PythonSourceStructureRequest.Move("captured-revision", "statement/0", 1))
        assertTrue(result.applied)
        assertEquals(changed, result.analysis.source)
        assertEquals(PythonSourceTextPatch(PythonSourceSpan(offset, offset + expected.length), expected, replacement), result.sourcePatch)
        assertEquals(1, calls)
        for (direction in listOf(-2, 0, 2)) {
            try {
                PythonSourceStructureRequest.Move("captured-revision", "statement/0", direction)
                throw AssertionError("A move must address only its immediately adjacent sibling")
            } catch (expectedFailure: IllegalArgumentException) {
                assertTrue(expectedFailure.message.orEmpty().isNotBlank())
            }
        }
    }

    @Test
    fun `structural transport sends typed templates as data with exact revision and insertion anchor`() = runTest {
        val source = "# Source is data, even when it contains code\nraise RuntimeError('never execute')\n"
        val templates = listOf(
            PythonSourceTemplate.Report("quote ' newline\n🙂"),
            PythonSourceTemplate.Delay(1.25),
            PythonSourceTemplate.If(true, false),
            PythonSourceTemplate.ImageIf("target:🙂", 5.5, true),
            PythonSourceTemplate.Repeat(4),
            PythonSourceTemplate.Function("battle"),
            PythonSourceTemplate.Call("battle"),
            PythonSourceTemplate.StartRoutine("battle", "Battle watcher"),
            PythonSourceTemplate.ImageExecutionGroup("Ready action", "cancel", "target:🙂"),
            PythonSourceTemplate.TapGroupResult("_macrion_group_1"),
            PythonSourceTemplate.ExecutionGroup("Battle actions", "concurrent"),
            PythonSourceTemplate.CancellationHandler,
            PythonSourceTemplate.Parallel("attack", "Owned attack loop"),
            PythonSourceTemplate.StopMacro,
            PythonSourceTemplate.Assign("observed", PythonSourceValue.ImageWait("ready", 5.0)),
            PythonSourceTemplate.ValueIf(PythonSourceValue.Reference("observed"), false),
            PythonSourceTemplate.ReportValue(PythonSourceValue.Setting("battle_count")),
            PythonSourceTemplate.TapObservedResult("observed"),
        )
        val kinds = listOf("report", "delay", "if", "image_if", "repeat", "function", "call", "start_routine",
            "image_execution_group", "tap_group_result", "execution_group", "cancellation_handler", "parallel", "stop_macro",
            "assign", "value_if", "report_value", "tap_observed_result")
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            assertEquals(2, arguments.size)
            assertEquals(source, arguments.first())
            val request = JSONObject(arguments.last())
            assertEquals("source-revision", request.getString("revision"))
            assertEquals("insert", request.getString("operation"))
            assertEquals("statement:0/body", request.getString("block_id"))
            if (calls == 0) assertTrue(request.isNull("before_statement_id"))
            else assertEquals("statement:0/body:0", request.getString("before_statement_id"))
            val template = request.getJSONObject("template")
            assertEquals(kinds[calls], template.getString("kind"))
            when (calls++) {
                0 -> assertEquals("quote ' newline\n🙂", template.getString("text"))
                1 -> assertEquals(1.25, template.getDouble("seconds"), 0.0)
                2 -> {
                    assertEquals("boolean", template.getJSONObject("condition").getString("kind"))
                    assertTrue(template.getJSONObject("condition").getBoolean("value"))
                    assertFalse(template.getBoolean("include_else"))
                }
                3 -> {
                    assertEquals(setOf("kind", "target_id", "timeout_seconds", "include_else"), template.keys().asSequence().toSet())
                    assertEquals("target:🙂", template.getString("target_id"))
                    assertEquals(5.5, template.getDouble("timeout_seconds"), 0.0)
                    assertTrue(template.getBoolean("include_else"))
                }
                4 -> assertEquals(4, template.getInt("count"))
                5, 6 -> assertEquals("battle", template.getString("name"))
                7 -> {
                    assertEquals("battle", template.getString("name"))
                    assertEquals("Battle watcher", template.getString("label"))
                }
                8 -> {
                    assertEquals(setOf("kind", "label", "policy", "target_id"), template.keys().asSequence().toSet())
                    assertEquals("Ready action", template.getString("label"))
                    assertEquals("cancel", template.getString("policy"))
                    assertEquals("target:🙂", template.getString("target_id"))
                }
                9 -> assertEquals("_macrion_group_1", template.getString("binding"))
                10 -> {
                    assertEquals(setOf("kind", "label", "policy"), template.keys().asSequence().toSet())
                    assertEquals("Battle actions", template.getString("label"))
                    assertEquals("concurrent", template.getString("policy"))
                }
                11, 13 -> assertEquals(setOf("kind"), template.keys().asSequence().toSet())
                12 -> {
                    assertEquals(setOf("kind", "name", "label"), template.keys().asSequence().toSet())
                    assertEquals("attack", template.getString("name"))
                    assertEquals("Owned attack loop", template.getString("label"))
                }
                14 -> {
                    assertEquals(setOf("kind", "name", "value"), template.keys().asSequence().toSet())
                    assertEquals("observed", template.getString("name"))
                    val value = template.getJSONObject("value")
                    assertEquals("image_wait", value.getString("kind"))
                    assertEquals("ready", value.getString("target_id"))
                    assertEquals(5.0, value.getDouble("timeout_seconds"), 0.0)
                }
                15 -> {
                    assertEquals(setOf("kind", "value", "include_else"), template.keys().asSequence().toSet())
                    val value = template.getJSONObject("value")
                    assertEquals("reference", value.getString("kind"))
                    assertEquals("observed", value.getString("name"))
                    assertFalse(template.getBoolean("include_else"))
                }
                16 -> {
                    assertEquals(setOf("kind", "value"), template.keys().asSequence().toSet())
                    val value = template.getJSONObject("value")
                    assertEquals("setting", value.getString("kind"))
                    assertEquals("battle_count", value.getString("key"))
                }
                17 -> {
                    assertEquals(setOf("kind", "name"), template.keys().asSequence().toSet())
                    assertEquals("observed", template.getString("name"))
                }
            }
            JSONObject().put("applied", false).put("analysis", analysisJson(source))
                .put("rejection", "Fixture rejection").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))

        templates.forEachIndexed { index, template ->
            val result = analyzer.applyStructure(source, PythonSourceStructureRequest.Insert(
                "source-revision", "statement:0/body", if (index == 0) null else "statement:0/body:0", template,
            ))
            assertFalse(result.applied)
            assertNull(result.sourcePatch)
            assertEquals("Fixture rejection", result.rejection)
        }
        assertEquals(templates.size, calls)
    }

    @Test
    fun `gesture transport preserves typed coordinates and omits default durations`() = runTest {
        val source = "# preserved draft\n"
        val templates = listOf(
            PythonSourceTemplate.Tap(PythonSourceValue.IntegerLiteral(123), PythonSourceValue.IntegerLiteral(456)),
            PythonSourceTemplate.Swipe(
                PythonSourceValue.Reference("origin_x"),
                PythonSourceValue.Setting("origin_y"),
                PythonSourceValue.FunctionCall("destination", listOf(PythonSourceArgument(PythonSourceValue.IntegerLiteral(2)))),
                PythonSourceValue.DecimalLiteral(789.5),
            ),
            PythonSourceTemplate.TapObservedResult("observed"),
            PythonSourceTemplate.TapGroupResult("group"),
            PythonSourceTemplate.TapGroupResult("group", "ready"),
        )
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            assertEquals(source, arguments.first())
            val template = JSONObject(arguments.last()).getJSONObject("template")
            assertFalse("An omitted duration must retain the Python API default", template.has("duration"))
            when (calls++) {
                0 -> {
                    assertEquals(setOf("kind", "x", "y"), template.keys().asSequence().toSet())
                    assertEquals("tap", template.getString("kind"))
                    assertEquals("int", template.getJSONObject("x").getString("kind"))
                    assertEquals(123, template.getJSONObject("x").getInt("value"))
                    assertEquals("int", template.getJSONObject("y").getString("kind"))
                    assertEquals(456, template.getJSONObject("y").getInt("value"))
                }
                1 -> {
                    assertEquals(setOf("kind", "start_x", "start_y", "end_x", "end_y"), template.keys().asSequence().toSet())
                    assertEquals("swipe", template.getString("kind"))
                    assertEquals("reference", template.getJSONObject("start_x").getString("kind"))
                    assertEquals("origin_x", template.getJSONObject("start_x").getString("name"))
                    assertEquals("setting", template.getJSONObject("start_y").getString("kind"))
                    assertEquals("origin_y", template.getJSONObject("start_y").getString("key"))
                    val destination = template.getJSONObject("end_x")
                    assertEquals("function_call", destination.getString("kind"))
                    assertEquals("destination", destination.getString("name"))
                    val argument = destination.getJSONArray("arguments").getJSONObject(0)
                    assertFalse(argument.has("name"))
                    assertEquals("int", argument.getJSONObject("value").getString("kind"))
                    assertEquals(2, argument.getJSONObject("value").getInt("value"))
                    assertEquals("decimal", template.getJSONObject("end_y").getString("kind"))
                    assertEquals(789.5, template.getJSONObject("end_y").getDouble("value"), 0.0)
                }
                2 -> {
                    assertEquals(setOf("kind", "name"), template.keys().asSequence().toSet())
                    assertEquals("tap_observed_result", template.getString("kind"))
                    assertEquals("observed", template.getString("name"))
                }
                3 -> {
                    assertEquals(setOf("kind", "binding"), template.keys().asSequence().toSet())
                    assertEquals("tap_group_result", template.getString("kind"))
                    assertEquals("group", template.getString("binding"))
                }
                4 -> {
                    assertEquals(setOf("kind", "binding", "alias"), template.keys().asSequence().toSet())
                    assertEquals("tap_group_result", template.getString("kind"))
                    assertEquals("group", template.getString("binding"))
                    assertEquals("ready", template.getString("alias"))
                }
            }
            JSONObject().put("applied", false).put("analysis", analysisJson(source))
                .put("rejection", "Fixture rejection").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        templates.forEach { template ->
            assertFalse(analyzer.applyStructure(source, PythonSourceStructureRequest.Insert(
                "source-revision", "statement", null, template,
            )).applied)
        }
        assertEquals(templates.size, calls)
    }

    @Test
    fun `gesture durations transport expressions as typed data in every tap and swipe form`() = runTest {
        val durationCall = PythonSourceValue.FunctionCall("hold_seconds", listOf(
            PythonSourceArgument(PythonSourceValue.Setting("speed"), "speed"),
        ))
        val templates = listOf(
            PythonSourceTemplate.Tap(
                PythonSourceValue.Reference("x"), PythonSourceValue.Reference("y"), PythonSourceValue.DecimalLiteral(0.25),
            ),
            PythonSourceTemplate.Swipe(
                PythonSourceValue.IntegerLiteral(1), PythonSourceValue.IntegerLiteral(2),
                PythonSourceValue.IntegerLiteral(3), PythonSourceValue.IntegerLiteral(4), durationCall,
            ),
            PythonSourceTemplate.TapObservedResult("observed", PythonSourceValue.Setting("hold_duration")),
            PythonSourceTemplate.TapGroupResult("group", "ready", PythonSourceValue.Reference("duration")),
            PythonSourceTemplate.TapGroupResult("group", duration = durationCall),
        )
        val kinds = listOf("tap", "swipe", "tap_observed_result", "tap_group_result", "tap_group_result")
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            val template = JSONObject(arguments.last()).getJSONObject("template")
            assertEquals(kinds[calls], template.getString("kind"))
            val duration = template.getJSONObject("duration")
            when (calls++) {
                0 -> {
                    assertEquals(setOf("kind", "value"), duration.keys().asSequence().toSet())
                    assertEquals("decimal", duration.getString("kind"))
                    assertEquals(0.25, duration.getDouble("value"), 0.0)
                }
                1, 4 -> {
                    assertEquals("function_call", duration.getString("kind"))
                    assertEquals("hold_seconds", duration.getString("name"))
                    val argument = duration.getJSONArray("arguments").getJSONObject(0)
                    assertEquals("speed", argument.getString("name"))
                    assertEquals("setting", argument.getJSONObject("value").getString("kind"))
                    assertEquals("speed", argument.getJSONObject("value").getString("key"))
                    if (template.getString("kind") == "tap_group_result") assertFalse(template.has("alias"))
                }
                2 -> {
                    assertEquals(setOf("kind", "key"), duration.keys().asSequence().toSet())
                    assertEquals("setting", duration.getString("kind"))
                    assertEquals("hold_duration", duration.getString("key"))
                }
                3 -> {
                    assertEquals(setOf("kind", "name"), duration.keys().asSequence().toSet())
                    assertEquals("reference", duration.getString("kind"))
                    assertEquals("duration", duration.getString("name"))
                    assertEquals("ready", template.getString("alias"))
                }
            }
            JSONObject().put("applied", false).put("analysis", analysisJson("# exact\n"))
                .put("rejection", "Fixture rejection").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        templates.forEach { template ->
            assertFalse(analyzer.applyStructure("# exact\n", PythonSourceStructureRequest.Insert(
                "source-revision", "statement", null, template,
            )).applied)
        }
        assertEquals(templates.size, calls)
    }

    @Test
    fun `shared values transport as typed data including exact signed integers and escaped text`() = runTest {
        val values = listOf(
            PythonSourceValue.BooleanLiteral(false),
            PythonSourceValue.IntegerLiteral(Long.MIN_VALUE),
            PythonSourceValue.IntegerLiteral(Long.MAX_VALUE),
            PythonSourceValue.DecimalLiteral(-2.5),
            PythonSourceValue.DecimalLiteral(2.0),
            PythonSourceValue.TextLiteral("'); evil(); #\n🙂"),
            PythonSourceValue.Reference("K"),
            PythonSourceValue.Setting("reward_toggle"),
            PythonSourceValue.ImageCheck("ready:🙂"),
            PythonSourceValue.ImageWait("done", 0.5),
        )
        val kinds = listOf("bool", "int", "int", "decimal", "decimal", "text", "reference", "setting", "image_check", "image_wait")
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            assertEquals("# untouched\n", arguments.first())
            val template = JSONObject(arguments.last()).getJSONObject("template")
            assertEquals("assign", template.getString("kind"))
            assertEquals("observed", template.getString("name"))
            val value = template.getJSONObject("value")
            assertEquals(kinds[calls], value.getString("kind"))
            when (calls++) {
                0 -> {
                    assertEquals(setOf("kind", "value"), value.keys().asSequence().toSet())
                    assertFalse(value.getBoolean("value"))
                }
                1 -> assertEquals(Long.MIN_VALUE, value.getLong("value"))
                2 -> assertEquals(Long.MAX_VALUE, value.getLong("value"))
                3 -> assertEquals(-2.5, value.getDouble("value"), 0.0)
                4 -> assertEquals(2.0, value.getDouble("value"), 0.0)
                5 -> assertEquals("'); evil(); #\n🙂", value.getString("value"))
                6 -> {
                    assertEquals(setOf("kind", "name"), value.keys().asSequence().toSet())
                    assertEquals("K", value.getString("name"))
                }
                7 -> {
                    assertEquals(setOf("kind", "key"), value.keys().asSequence().toSet())
                    assertEquals("reward_toggle", value.getString("key"))
                }
                8 -> {
                    assertEquals(setOf("kind", "target_id"), value.keys().asSequence().toSet())
                    assertEquals("ready:🙂", value.getString("target_id"))
                }
                9 -> {
                    assertEquals(setOf("kind", "target_id", "timeout_seconds"), value.keys().asSequence().toSet())
                    assertEquals("done", value.getString("target_id"))
                    assertEquals(0.5, value.getDouble("timeout_seconds"), 0.0)
                }
            }
            JSONObject().put("applied", false).put("analysis", analysisJson("# untouched\n"))
                .put("rejection", "Fixture rejection").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))

        values.forEach { value ->
            val result = analyzer.applyStructure("# untouched\n", PythonSourceStructureRequest.Insert(
                "source-revision", "statement", null, PythonSourceTemplate.Assign("observed", value),
            ))
            assertFalse(result.applied)
        }
        assertEquals(values.size, calls)
    }

    @Test
    fun `per-use thresholds transport only explicit overrides in all four image forms`() = runTest {
        val templates = listOf(
            PythonSourceTemplate.Assign("observed", PythonSourceValue.ImageCheck("ready", threshold = 1)),
            PythonSourceTemplate.Assign("observed", PythonSourceValue.ImageWait("ready", 5.0, threshold = 20)),
            PythonSourceTemplate.ImageIf("ready", 5.0, threshold = 7),
            PythonSourceTemplate.ImageExecutionGroup("Ready", "wait", "ready", threshold = 12),
        )
        val thresholds = listOf(1, 20, 7, 12)
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            assertEquals("# untouched\n", arguments.first())
            val template = JSONObject(arguments.last()).getJSONObject("template")
            val fields = if (template.has("value")) template.getJSONObject("value") else template
            assertEquals(thresholds[calls++], fields.getInt("threshold"))
            assertEquals("ready", fields.getString("target_id"))
            when (fields.getString("kind")) {
                "image_check" -> assertEquals(setOf("kind", "target_id", "threshold"), fields.keys().asSequence().toSet())
                "image_wait" -> assertEquals(setOf("kind", "target_id", "timeout_seconds", "threshold"), fields.keys().asSequence().toSet())
                "image_if" -> assertEquals(setOf("kind", "target_id", "timeout_seconds", "include_else", "threshold"), fields.keys().asSequence().toSet())
                "image_execution_group" -> assertEquals(setOf("kind", "label", "policy", "target_id", "threshold"), fields.keys().asSequence().toSet())
                else -> throw AssertionError("Unexpected image form")
            }
            JSONObject().put("applied", false).put("analysis", analysisJson("# untouched\n"))
                .put("rejection", "Fixture rejection").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))

        templates.forEach { template ->
            assertFalse(analyzer.applyStructure("# untouched\n", PythonSourceStructureRequest.Insert(
                "source-revision", "statement", null, template,
            )).applied)
        }
        assertEquals(templates.size, calls)
    }

    @Test
    fun `color transport preserves all single forms and optional override fields`() = runTest {
        val source = "# exact color draft\r\n"
        val region = PythonSourceRegion(2, 3, Int.MAX_VALUE, Int.MAX_VALUE)
        val target = "green:🙂'\n"
        val templates = listOf(false, true).flatMap { overrides ->
            val threshold = if (overrides) 7 else null
            val selected = if (overrides) region else null
            listOf(
                PythonSourceTemplate.Assign("observed", PythonSourceValue.ColorCheck(target, threshold, selected)),
                PythonSourceTemplate.Assign("observed", PythonSourceValue.ColorWait(target, 5.5, threshold, selected)),
                PythonSourceTemplate.ColorIf(target, 5.5, false, threshold, selected),
                PythonSourceTemplate.ColorExecutionGroup("Green action", "cancel", target, threshold, selected),
            )
        }
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            assertEquals(source, arguments.first())
            val template = JSONObject(arguments.last()).getJSONObject("template")
            val fields = if (template.has("value")) template.getJSONObject("value") else template
            val kind = listOf("color_check", "color_wait", "color_if", "color_execution_group")[calls % 4]
            assertEquals(kind, fields.getString("kind"))
            assertEquals(target, fields.getString("target_id"))
            val expectedKeys = mutableSetOf("kind", "target_id")
            if (calls % 4 in 1..2) {
                expectedKeys.add("timeout_seconds")
                assertEquals(5.5, fields.getDouble("timeout_seconds"), 0.0)
            }
            if (calls % 4 == 2) {
                expectedKeys.add("include_else")
                assertFalse(fields.getBoolean("include_else"))
            }
            if (calls % 4 == 3) {
                expectedKeys.addAll(listOf("label", "policy"))
                assertEquals("Green action", fields.getString("label"))
                assertEquals("cancel", fields.getString("policy"))
            }
            if (calls >= 4) {
                expectedKeys.addAll(listOf("threshold", "region"))
                assertEquals(7, fields.getInt("threshold"))
                val bounds = fields.getJSONObject("region")
                assertEquals(2, bounds.getInt("left"))
                assertEquals(3, bounds.getInt("top"))
                assertEquals(Int.MAX_VALUE, bounds.getInt("right"))
                assertEquals(Int.MAX_VALUE, bounds.getInt("bottom"))
            }
            assertEquals(expectedKeys, fields.keys().asSequence().toSet())
            calls++
            JSONObject().put("applied", false).put("analysis", analysisJson(source))
                .put("rejection", "Fixture rejection").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        templates.forEach { template ->
            assertFalse(analyzer.applyStructure(source, PythonSourceStructureRequest.Insert(
                "source-revision", "statement", null, template,
            )).applied)
        }
        assertEquals(templates.size, calls)
    }

    @Test
    fun `text detection transport preserves similarity and omits inherited image threshold fields`() = runTest {
        val source = "# exact text draft\r\n"
        val region = PythonSourceRegion(2, 3, Int.MAX_VALUE, Int.MAX_VALUE)
        val target = "label:🙂'\n"
        val templates = listOf(null, 80, 95).flatMap { similarity ->
            val selected = if (similarity == null) null else region
            listOf(
                PythonSourceTemplate.Assign("observed", PythonSourceValue.TextCheck(target, similarity, selected)),
                PythonSourceTemplate.Assign("observed", PythonSourceValue.TextWait(target, 5.5, similarity, selected)),
                PythonSourceTemplate.TextIf(target, 5.5, false, similarity, selected),
                PythonSourceTemplate.TextExecutionGroup("Text action", "cancel", target, similarity, selected),
            )
        }
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            assertEquals(source, arguments.first())
            val template = JSONObject(arguments.last()).getJSONObject("template")
            val fields = if (template.has("value")) template.getJSONObject("value") else template
            assertEquals(listOf("text_check", "text_wait", "text_if", "text_execution_group")[calls % 4], fields.getString("kind"))
            assertEquals(target, fields.getString("target_id"))
            val expectedKeys = mutableSetOf("kind", "target_id")
            if (calls % 4 in 1..2) {
                expectedKeys.add("timeout_seconds")
                assertEquals(5.5, fields.getDouble("timeout_seconds"), 0.0)
            }
            if (calls % 4 == 2) {
                expectedKeys.add("include_else")
                assertFalse(fields.getBoolean("include_else"))
            }
            if (calls % 4 == 3) {
                expectedKeys.addAll(listOf("label", "policy"))
                assertEquals("Text action", fields.getString("label"))
                assertEquals("cancel", fields.getString("policy"))
            }
            if (calls >= 4) {
                expectedKeys.addAll(listOf("min_similarity", "region"))
                assertEquals(if (calls < 8) 80 else 95, fields.getInt("min_similarity"))
                val bounds = fields.getJSONObject("region")
                assertEquals(2, bounds.getInt("left"))
                assertEquals(3, bounds.getInt("top"))
                assertEquals(Int.MAX_VALUE, bounds.getInt("right"))
                assertEquals(Int.MAX_VALUE, bounds.getInt("bottom"))
            }
            assertEquals(expectedKeys, fields.keys().asSequence().toSet())
            assertFalse(fields.has("threshold"))
            calls++
            JSONObject().put("applied", false).put("analysis", analysisJson(source))
                .put("rejection", "Fixture rejection").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        templates.forEach { template ->
            assertFalse(analyzer.applyStructure(source, PythonSourceStructureRequest.Insert(
                "source-revision", "statement", null, template,
            )).applied)
        }
        assertEquals(templates.size, calls)
    }

    @Test
    fun `mixed conditions retain leaf kinds in the existing combined form transport`() = runTest {
        val region = PythonSourceRegion(1, 2, 20, 30)
        val condition = PythonSourceImageCondition.All(listOf(
            PythonSourceImageCondition.Image("ready", "ready image"),
            PythonSourceImageCondition.Not(PythonSourceImageCondition.Color("green:🙂", "green color", 20, region)),
            PythonSourceImageCondition.Text("label:🙂", "start text", 80, region),
        ))
        val templates = listOf(
            PythonSourceTemplate.Assign("observed", PythonSourceValue.ImagesCheck(condition)),
            PythonSourceTemplate.Assign("observed", PythonSourceValue.ImagesWait(condition, 5.5)),
            PythonSourceTemplate.ImagesIf(condition, 5.5, false),
            PythonSourceTemplate.ImagesExecutionGroup("Mixed", "wait", condition),
        )
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            val template = JSONObject(arguments.last()).getJSONObject("template")
            val fields = if (template.has("value")) template.getJSONObject("value") else template
            assertEquals(listOf("images_check", "images_wait", "images_if", "images_execution_group")[calls++], fields.getString("kind"))
            val children = fields.getJSONObject("condition").getJSONArray("children")
            val image = children.getJSONObject(0)
            assertEquals(setOf("kind", "alias", "target_id"), image.keys().asSequence().toSet())
            assertEquals("image", image.getString("kind"))
            assertEquals("ready image", image.getString("target_id"))
            val color = children.getJSONObject(1).getJSONObject("child")
            assertEquals(setOf("kind", "alias", "target_id", "threshold", "region"), color.keys().asSequence().toSet())
            assertEquals("color", color.getString("kind"))
            assertEquals("green:🙂", color.getString("alias"))
            assertEquals("green color", color.getString("target_id"))
            assertEquals(20, color.getInt("threshold"))
            assertEquals(20, color.getJSONObject("region").getInt("right"))
            val text = children.getJSONObject(2)
            assertEquals(setOf("kind", "alias", "target_id", "min_similarity", "region"), text.keys().asSequence().toSet())
            assertEquals("text", text.getString("kind"))
            assertEquals("label:🙂", text.getString("alias"))
            assertEquals("start text", text.getString("target_id"))
            assertEquals(80, text.getInt("min_similarity"))
            assertEquals(20, text.getJSONObject("region").getInt("right"))
            assertFalse(fields.has("threshold"))
            assertFalse(fields.has("region"))
            assertFalse(fields.has("min_similarity"))
            JSONObject().put("applied", false).put("analysis", analysisJson(""))
                .put("rejection", "Fixture rejection").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        templates.forEach { template ->
            assertFalse(analyzer.applyStructure("", PythonSourceStructureRequest.Insert(
                "source-revision", "statement", null, template,
            )).applied)
        }
        assertEquals(templates.size, calls)
    }

    @Test
    fun `regions transport exact optional pixel bounds through single and combined image forms`() = runTest {
        val region = PythonSourceRegion(0, 3, Int.MAX_VALUE, Int.MAX_VALUE)
        val singleTemplates = listOf(region, null).flatMap { selected ->
            listOf(
                PythonSourceTemplate.Assign("observed", PythonSourceValue.ImageCheck("ready:🙂", region = selected)),
                PythonSourceTemplate.Assign("observed", PythonSourceValue.ImageWait("ready:🙂", 5.0, 7, selected)),
                PythonSourceTemplate.ImageIf("ready:🙂", 5.0, region = selected),
                PythonSourceTemplate.ImageExecutionGroup("Ready", "wait", "ready:🙂", 7, selected),
            )
        }
        val condition = PythonSourceImageCondition.All(listOf(
            PythonSourceImageCondition.Image("ready:🙂", "target:ready", 3, region),
            PythonSourceImageCondition.Not(PythonSourceImageCondition.Image("done", "target:done")),
        ))
        val templates = singleTemplates + listOf(
            PythonSourceTemplate.Assign("observed", PythonSourceValue.ImagesCheck(condition)),
            PythonSourceTemplate.Assign("observed", PythonSourceValue.ImagesWait(condition, 5.0)),
            PythonSourceTemplate.ImagesIf(condition, 5.0),
            PythonSourceTemplate.ImagesExecutionGroup("Together", "cancel", condition),
        )
        var calls = 0
        fun assertRegion(value: JSONObject) {
            assertEquals(setOf("left", "top", "right", "bottom"), value.keys().asSequence().toSet())
            assertEquals(0, value.getInt("left"))
            assertEquals(3, value.getInt("top"))
            assertEquals(Int.MAX_VALUE, value.getInt("right"))
            assertEquals(Int.MAX_VALUE, value.getInt("bottom"))
            listOf("left", "top", "right", "bottom").forEach { assertTrue(value.get(it) is Int) }
        }
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            assertEquals("# exact draft\r\n", arguments.first())
            val template = JSONObject(arguments.last()).getJSONObject("template")
            val fields = if (template.has("value")) template.getJSONObject("value") else template
            if (calls < 8) {
                assertEquals("ready:🙂", fields.getString("target_id"))
                if (calls < 4) assertRegion(fields.getJSONObject("region"))
                else assertFalse(fields.has("region"))
                if (calls % 4 in listOf(1, 3)) assertEquals(7, fields.getInt("threshold"))
                else assertFalse(fields.has("threshold"))
            } else {
                assertFalse(fields.has("region"))
                val children = fields.getJSONObject("condition").getJSONArray("children")
                val first = children.getJSONObject(0)
                assertEquals(setOf("kind", "alias", "target_id", "threshold", "region"), first.keys().asSequence().toSet())
                assertEquals("ready:🙂", first.getString("alias"))
                assertEquals(3, first.getInt("threshold"))
                assertRegion(first.getJSONObject("region"))
                val second = children.getJSONObject(1).getJSONObject("child")
                assertEquals(setOf("kind", "alias", "target_id"), second.keys().asSequence().toSet())
                assertEquals("done", second.getString("alias"))
            }
            calls++
            JSONObject().put("applied", false).put("analysis", analysisJson("# exact draft\r\n"))
                .put("rejection", "Fixture rejection").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        templates.forEach { template ->
            assertFalse(analyzer.applyStructure("# exact draft\r\n", PythonSourceStructureRequest.Insert(
                "source-revision", "statement", null, template,
            )).applied)
        }
        assertEquals(templates.size, calls)
    }

    @Test
    fun `region construction rejects negative or empty rectangles`() {
        val invalid = listOf(
            intArrayOf(-1, 0, 10, 10), intArrayOf(0, -1, 10, 10),
            intArrayOf(0, 0, -1, 10), intArrayOf(0, 0, 10, -1),
            intArrayOf(0, 0, 0, 10), intArrayOf(0, 0, 10, 0),
            intArrayOf(10, 0, 9, 10), intArrayOf(0, 10, 10, 9),
            intArrayOf(Int.MAX_VALUE, 0, Int.MAX_VALUE, 10),
        )
        invalid.forEach { bounds ->
            try {
                PythonSourceRegion(bounds[0], bounds[1], bounds[2], bounds[3])
                throw AssertionError("Expected invalid rectangle rejection")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().isNotEmpty())
            }
        }
    }

    @Test
    fun `gesture serialization shares its value budget and rejects excess before transport`() = runTest {
        val leaf = PythonSourceValue.IntegerLiteral(1)
        fun expression(nodes: Int) = PythonSourceValue.FunctionCall("choose",
            List(nodes - 1) { PythonSourceArgument(leaf) })
        var depthEight: PythonSourceValue = leaf
        repeat(7) { depthEight = PythonSourceValue.FunctionCall("choose", listOf(PythonSourceArgument(depthEight))) }
        val depthNine = PythonSourceValue.FunctionCall("choose", listOf(PythonSourceArgument(depthEight)))
        val bounded = listOf(
            PythonSourceTemplate.Tap(expression(32), expression(32)),
            PythonSourceTemplate.Swipe(expression(16), expression(16), expression(16), expression(16)),
            PythonSourceTemplate.Tap(depthEight, leaf, depthEight),
            PythonSourceTemplate.TapObservedResult("observed", depthEight),
            PythonSourceTemplate.TapGroupResult("group", duration = depthEight),
        )
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            calls++
            JSONObject().put("applied", false).put("analysis", analysisJson(""))
                .put("rejection", "Fixture rejection").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        bounded.forEach { template ->
            assertFalse(analyzer.applyStructure("", PythonSourceStructureRequest.Insert(
                "source-revision", "statement", null, template,
            )).applied)
        }
        assertEquals(bounded.size, calls)
        val excessive = listOf(
            PythonSourceTemplate.Tap(expression(32), expression(32), leaf),
            PythonSourceTemplate.Swipe(expression(16), expression(16), expression(16), expression(16), leaf),
            PythonSourceTemplate.Tap(depthNine, leaf),
            PythonSourceTemplate.Tap(leaf, depthNine),
            PythonSourceTemplate.Tap(leaf, leaf, depthNine),
            PythonSourceTemplate.TapObservedResult("observed", depthNine),
            PythonSourceTemplate.TapGroupResult("group", duration = depthNine),
        )
        excessive.forEach { template ->
            try {
                analyzer.applyStructure("", PythonSourceStructureRequest.Insert(
                    "source-revision", "statement", null, template,
                ))
                throw AssertionError("Expected value budget rejection for $template")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().isNotEmpty())
            }
        }
        assertEquals("Excessive values must be rejected before reaching the backend", bounded.size, calls)
    }

    @Test
    fun `combined insertion transport carries a bounded transient tree and named result references`() = runTest {
        val condition = PythonSourceImageCondition.All(listOf(
            PythonSourceImageCondition.Image("ready:🙂", "target:ready", 3),
            PythonSourceImageCondition.Not(PythonSourceImageCondition.Any(listOf(
                PythonSourceImageCondition.Image("done", "target:done"),
                PythonSourceImageCondition.Image("popup", "target:popup"),
            ))),
        ))
        val templates = listOf(
            PythonSourceTemplate.Assign("observed", PythonSourceValue.ImagesCheck(condition)),
            PythonSourceTemplate.Assign("observed", PythonSourceValue.ImagesWait(condition, 5.5)),
            PythonSourceTemplate.ImagesIf(condition, 5.5, false),
            PythonSourceTemplate.ImagesExecutionGroup("Together", "wait", condition),
            PythonSourceTemplate.TapGroupResult("group", "ready:🙂"),
        )
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            assertEquals("# exact draft\n", arguments.first())
            val template = JSONObject(arguments.last()).getJSONObject("template")
            if (calls == 4) {
                assertEquals("tap_group_result", template.getString("kind"))
                assertEquals("group", template.getString("binding"))
                assertEquals("ready:🙂", template.getString("alias"))
            } else {
                val fields = if (template.has("value")) template.getJSONObject("value") else template
                assertEquals(listOf("images_check", "images_wait", "images_if", "images_execution_group")[calls], fields.getString("kind"))
                val root = fields.getJSONObject("condition")
                assertEquals("all", root.getString("kind"))
                val children = root.getJSONArray("children")
                assertEquals(2, children.length())
                assertEquals("ready:🙂", children.getJSONObject(0).getString("alias"))
                assertEquals("target:ready", children.getJSONObject(0).getString("target_id"))
                assertEquals(3, children.getJSONObject(0).getInt("threshold"))
                assertEquals("not", children.getJSONObject(1).getString("kind"))
                val any = children.getJSONObject(1).getJSONObject("child")
                assertEquals("any", any.getString("kind"))
                assertFalse(any.getJSONArray("children").getJSONObject(0).has("threshold"))
                if (calls in 1..2) assertEquals(5.5, fields.getDouble("timeout_seconds"), 0.0)
                else assertFalse(fields.has("timeout_seconds"))
                if (calls == 2) assertFalse(fields.getBoolean("include_else"))
                if (calls == 3) assertEquals("wait", fields.getString("policy"))
            }
            calls++
            JSONObject().put("applied", false).put("analysis", analysisJson("# exact draft\n"))
                .put("rejection", "Fixture rejection").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        templates.forEach { template ->
            assertFalse(analyzer.applyStructure("# exact draft\n", PythonSourceStructureRequest.Insert(
                "source-revision", "statement", null, template,
            )).applied)
        }
        assertEquals(templates.size, calls)
    }

    @Test
    fun `combined condition serialization rejects invalid trees before host transport`() = runTest {
        val image = PythonSourceImageCondition.Image("ready", "target:ready")
        var tooDeep: PythonSourceImageCondition = image
        repeat(8) { tooDeep = PythonSourceImageCondition.Not(tooDeep) }
        val invalid = listOf(
            PythonSourceImageCondition.All(emptyList()),
            PythonSourceImageCondition.Any(emptyList()),
            PythonSourceImageCondition.All(listOf(image, image)),
            PythonSourceImageCondition.Image("", "target:ready"),
            PythonSourceImageCondition.Image("ready", ""),
            PythonSourceImageCondition.Image("ready", "target:ready", 0),
            PythonSourceImageCondition.Image("ready", "target:ready", 21),
            PythonSourceImageCondition.Color("", "target:green"),
            PythonSourceImageCondition.Color("green", ""),
            PythonSourceImageCondition.Color("green", "target:green", 0),
            PythonSourceImageCondition.Color("green", "target:green", 21),
            PythonSourceImageCondition.Text("", "target:label"),
            PythonSourceImageCondition.Text("label", ""),
            PythonSourceImageCondition.Text("label", "target:label", 79),
            PythonSourceImageCondition.Text("label", "target:label", 96),
            PythonSourceImageCondition.All(listOf(image, PythonSourceImageCondition.Color("ready", "target:green"))),
            PythonSourceImageCondition.All(listOf(image, PythonSourceImageCondition.Text("ready", "target:label"))),
            tooDeep,
            PythonSourceImageCondition.All(List(64) { PythonSourceImageCondition.Image("image$it", "target:ready") }),
        )
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            throw AssertionError("Invalid conditions must not reach the Python host")
        }, UnconfinedTestDispatcher(testScheduler))
        invalid.forEach { condition ->
            try {
                analyzer.applyStructure("", PythonSourceStructureRequest.Insert(
                    "source-revision", "statement", null, PythonSourceTemplate.ImagesIf(condition, 5.0),
                ))
                throw AssertionError("Expected rejection for $condition")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().isNotEmpty())
            }
        }
    }

    @Test
    fun `function transport preserves optional fields and forwards ordered typed arguments`() = runTest {
        val nested = PythonSourceValue.FunctionCall("choose", listOf(
            PythonSourceArgument(PythonSourceValue.NoneLiteral),
            PythonSourceArgument(PythonSourceValue.Setting("count"), "fallback"),
        ))
        val arguments = listOf(
            PythonSourceArgument(PythonSourceValue.TextLiteral("'); evil(); #\n🙂")),
            PythonSourceArgument(nested, "name"),
        )
        val templates = listOf(
            PythonSourceTemplate.Function("battle"),
            PythonSourceTemplate.Call("battle"),
            PythonSourceTemplate.StartRoutine("battle", "Battle"),
            PythonSourceTemplate.Parallel("battle", "Attack"),
            PythonSourceTemplate.Function("battle", listOf(
                PythonSourceParameter("required"),
                PythonSourceParameter("optional", PythonSourceValue.NoneLiteral),
                PythonSourceParameter("selected", nested),
            )),
            PythonSourceTemplate.Call("battle", arguments),
            PythonSourceTemplate.StartRoutine("battle", "Battle", arguments),
            PythonSourceTemplate.Parallel("battle", "Attack", arguments),
            PythonSourceTemplate.Return(),
            PythonSourceTemplate.Return(PythonSourceValue.NoneLiteral),
            PythonSourceTemplate.Return(nested),
            PythonSourceTemplate.Assign("result", nested),
        )
        var calls = 0
        fun assertNested(value: JSONObject) {
            assertEquals("function_call", value.getString("kind"))
            assertEquals("choose", value.getString("name"))
            val args = value.getJSONArray("arguments")
            assertFalse(args.getJSONObject(0).has("name"))
            assertEquals(setOf("kind"), args.getJSONObject(0).getJSONObject("value").keys().asSequence().toSet())
            assertEquals("none", args.getJSONObject(0).getJSONObject("value").getString("kind"))
            assertEquals("fallback", args.getJSONObject(1).getString("name"))
            assertEquals("count", args.getJSONObject(1).getJSONObject("value").getString("key"))
        }
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, inputs ->
            assertEquals("apply_structure", function)
            val template = JSONObject(inputs.last()).getJSONObject("template")
            when (calls++) {
                0, 1 -> assertEquals(setOf("kind", "name"), template.keys().asSequence().toSet())
                2, 3 -> assertEquals(setOf("kind", "name", "label"), template.keys().asSequence().toSet())
                4 -> {
                    val parameters = template.getJSONArray("parameters")
                    assertEquals(3, parameters.length())
                    assertFalse(parameters.getJSONObject(0).has("default"))
                    assertEquals("none", parameters.getJSONObject(1).getJSONObject("default").getString("kind"))
                    assertNested(parameters.getJSONObject(2).getJSONObject("default"))
                }
                5, 6, 7 -> {
                    val args = template.getJSONArray("arguments")
                    assertEquals(2, args.length())
                    assertFalse(args.getJSONObject(0).has("name"))
                    assertEquals("'); evil(); #\n🙂", args.getJSONObject(0).getJSONObject("value").getString("value"))
                    assertEquals("name", args.getJSONObject(1).getString("name"))
                    assertNested(args.getJSONObject(1).getJSONObject("value"))
                }
                8 -> assertEquals(setOf("kind"), template.keys().asSequence().toSet())
                9 -> assertEquals("none", template.getJSONObject("value").getString("kind"))
                10, 11 -> assertNested(template.getJSONObject("value"))
            }
            JSONObject().put("applied", false).put("analysis", analysisJson("# exact\n"))
                .put("rejection", "Fixture rejection").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        templates.forEach { template ->
            assertFalse(analyzer.applyStructure("# exact\n", PythonSourceStructureRequest.Insert(
                "source-revision", "statement", null, template,
            )).applied)
        }
        assertEquals(templates.size, calls)
    }

    @Test
    fun `recursive function value transport rejects deep large and cyclic editor inputs`() = runTest {
        var deep: PythonSourceValue = PythonSourceValue.NoneLiteral
        repeat(8) { deep = PythonSourceValue.FunctionCall("choose", listOf(PythonSourceArgument(deep))) }
        val cyclicArguments = mutableListOf<PythonSourceArgument>()
        val cyclic = PythonSourceValue.FunctionCall("choose", cyclicArguments)
        cyclicArguments.add(PythonSourceArgument(cyclic))
        val invalid = listOf(
            PythonSourceTemplate.Assign("result", deep),
            PythonSourceTemplate.Assign("result", cyclic),
            PythonSourceTemplate.Call("choose", List(64) { PythonSourceArgument(PythonSourceValue.NoneLiteral) }),
            PythonSourceTemplate.Parallel("choose", "Choose", List(65) { PythonSourceArgument(PythonSourceValue.NoneLiteral) }),
            PythonSourceTemplate.Function("choose", List(65) { PythonSourceParameter("p$it") }),
        )
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            throw AssertionError("Invalid editor inputs must not reach Python")
        }, UnconfinedTestDispatcher(testScheduler))
        invalid.forEach { template ->
            try {
                analyzer.applyStructure("", PythonSourceStructureRequest.Insert("revision", "statement", null, template))
                throw AssertionError("Expected input validation rejection")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().isNotEmpty())
            }
        }
    }

    @Test
    fun `block return capability defaults false and transports parser owned function context`() = runTest {
        val source = "def battle():\n    pass\n"
        val body = JSONObject().put("id", "statement/0/body").put("label", "Body")
            .put("can_return", true).put("statements", JSONArray())
        val statement = statementJson("statement/0", "FunctionDef", "def battle():", source.length)
            .put("blocks", JSONArray().put(body))
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            analysisJson(source).put("statements", JSONArray().put(statement)).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        val analysis = analyzer.analyze(source)
        assertFalse(analysis.rootBlock!!.canReturn)
        assertTrue(analysis.statements.single().blocks.single().canReturn)
    }

    @Test
    fun `JSON block metadata transports scoped image matches and preserves optional labels`() = runTest {
        val source = "# Parser fixture, never executed\n"
        val allowed = JSONObject().put("id", "statement:0/body:0/body").put("label", "Body")
            .put("statements", JSONArray()).put("image_results", JSONArray()
                .put(JSONObject().put("binding", "_macrion_group_1").put("target_id", "ready:🙂").put("label", "Ready action"))
                .put(JSONObject().put("binding", "K").put("target_id", "popup").put("label", JSONObject.NULL))
                .put(JSONObject().put("binding", "legacy").put("target_id", "older"))
                .put(JSONObject().put("binding", "batch").put("target_id", "ready").put("label", "Together").put("alias", "ready:🙂")))
        val guard = statementJson("statement:0/body:0", "If", "Allowed branch", source.length)
            .put("blocks", JSONArray().put(allowed))
        val body = JSONObject().put("id", "statement:0/body").put("label", "Body")
            .put("statements", JSONArray().put(guard)).put("image_results", JSONArray())
        val group = statementJson("statement:0", "With", "Screen-linked group", source.length)
            .put("blocks", JSONArray().put(body))
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            analysisJson(source).put("statements", JSONArray().put(group)).toString()
        }, UnconfinedTestDispatcher(testScheduler))

        val analysis = analyzer.analyze(source)
        assertTrue(analysis.rootBlock!!.imageResults.isEmpty())
        val groupBody = analysis.statements.single().blocks.single()
        assertTrue(groupBody.imageResults.isEmpty())
        assertEquals(listOf(
            PythonSourceImageResult("_macrion_group_1", "ready:🙂", "Ready action"),
            PythonSourceImageResult("K", "popup"),
            PythonSourceImageResult("legacy", "older"),
            PythonSourceImageResult("batch", "ready", "Together", "ready:🙂"),
        ), groupBody.statements.single().blocks.single().imageResults)
    }

    @Test
    fun `delete transport returns one exact UTF16 source patch without executing authored code`() = runTest {
        val source = "# 🙂\r\nmacro.report('ready')\r\n"
        val removed = "macro.report('ready')\r\n"
        val offset = source.indexOf(removed)
        val edited = source.substring(0, offset)
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            assertEquals(source, arguments.first())
            val request = JSONObject(arguments.last())
            assertEquals("delete", request.getString("operation"))
            assertEquals("source-revision", request.getString("revision"))
            assertEquals("statement:0", request.getString("statement_id"))
            assertFalse(request.has("template"))
            JSONObject().put("applied", true).put("analysis", analysisJson(edited))
                .put("rejection", JSONObject.NULL).put("source_patch", JSONObject()
                    .put("span", JSONObject().put("start", offset).put("end", source.length))
                    .put("expected_text", removed).put("replacement_text", "")).toString()
        }, UnconfinedTestDispatcher(testScheduler))

        val result = analyzer.applyStructure(source, PythonSourceStructureRequest.Delete("source-revision", "statement:0"))
        assertTrue(result.applied)
        assertEquals(edited, result.analysis.source)
        assertEquals(PythonSourceTextPatch(PythonSourceSpan(offset, source.length), removed, ""), result.sourcePatch)
        assertNull(result.rejection)
    }

    @Test
    fun `expression projection parses typed operands and loop capabilities with exact source spans`() = runTest {
        val source = "# 🙂\r\nx = remaining > 0\r\n"
        val text = "remaining > 0"
        val span = PythonSourceSpan(source.indexOf(text), source.indexOf(text) + text.length)
        val value = JSONObject().put("kind", "binary").put("operator", ">")
            .put("left", JSONObject().put("kind", "reference").put("name", "remaining"))
            .put("right", JSONObject().put("kind", "int").put("value", 0))
        val expression = JSONObject().put("id", "statement/0/expression/value")
            .put("span", JSONObject().put("start", span.start).put("end", span.end))
            .put("source_text", text).put("value", value)
        val body = JSONObject().put("id", "statement/0/body").put("label", "Body")
            .put("can_break", true).put("can_continue", true).put("statements", JSONArray())
        val statement = statementJson("statement/0", "Assign", "x = remaining > 0", source.length)
            .put("expressions", JSONArray().put(expression)).put("blocks", JSONArray().put(body))
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            analysisJson(source).put("statements", JSONArray().put(statement)).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        val analysis = analyzer.analyze(source)
        assertEquals(PythonSourceExpression("statement/0/expression/value", span, text,
            PythonSourceValue.Binary(PythonSourceValue.Reference("remaining"), ">", PythonSourceValue.IntegerLiteral(0))),
            analysis.statements.single().expressions.single())
        assertTrue(analysis.statements.single().blocks.single().canBreak)
        assertTrue(analysis.statements.single().blocks.single().canContinue)
        assertFalse(analysis.rootBlock!!.canBreak)
        assertFalse(analysis.rootBlock!!.canContinue)
    }

    @Test
    fun `control flow templates and expression replacement transport only typed values and exact patch`() = runTest {
        val source = "x = count\n"
        val value = PythonSourceValue.Binary(PythonSourceValue.Setting("rounds"), "+",
            PythonSourceValue.Unary("-", PythonSourceValue.IntegerLiteral(2)))
        val templates = listOf(PythonSourceTemplate.RepeatValue(value), PythonSourceTemplate.While(value),
            PythonSourceTemplate.Break, PythonSourceTemplate.Continue)
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            assertEquals(source, arguments.first())
            val request = JSONObject(arguments.last())
            assertEquals("revision", request.getString("revision"))
            if (calls < templates.size) {
                assertEquals("insert", request.getString("operation"))
                val template = request.getJSONObject("template")
                assertEquals(listOf("repeat_value", "while", "break", "continue")[calls], template.getString("kind"))
                if (calls < 2) {
                    val serialized = template.getJSONObject(if (calls == 0) "count" else "value")
                    assertEquals("binary", serialized.getString("kind"))
                    assertEquals("+", serialized.getString("operator"))
                    assertEquals("rounds", serialized.getJSONObject("left").getString("key"))
                    assertEquals("-", serialized.getJSONObject("right").getString("operator"))
                }
            } else {
                assertEquals("replace_expression", request.getString("operation"))
                assertEquals("statement/0/expression/value", request.getString("field_id"))
                assertEquals("binary", request.getJSONObject("value").getString("kind"))
                assertFalse(request.has("span")) // The current trusted parser owns the range.
            }
            calls++
            JSONObject().put("applied", true).put("analysis", analysisJson("x = 2\n"))
                .put("rejection", JSONObject.NULL).put("source_patch", JSONObject()
                    .put("span", JSONObject().put("start", 4).put("end", 9))
                    .put("expected_text", "count").put("replacement_text", "2")).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        templates.forEach {
            assertTrue(analyzer.applyStructure(source, PythonSourceStructureRequest.Insert("revision", "statement", null, it)).applied)
        }
        val result = analyzer.applyStructure(source,
            PythonSourceStructureRequest.ReplaceExpression("revision", "statement/0/expression/value", value))
        assertEquals(PythonSourceTextPatch(PythonSourceSpan(4, 9), "count", "2"), result.sourcePatch)
        assertEquals(5, calls)
    }

    @Test
    fun `decimal negative zero keeps its sign at exact value depth and node boundaries`() = runTest {
        var nested: PythonSourceValue = PythonSourceValue.DecimalLiteral(-0.0)
        repeat(7) { nested = PythonSourceValue.Unary("+", nested) }
        val wide = PythonSourceValue.FunctionCall("choose", List(63) {
            PythonSourceArgument(PythonSourceValue.DecimalLiteral(if (it == 62) -0.0 else 0.0))
        })
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, arguments ->
            val value = JSONObject(arguments.last()).getJSONObject("value")
            if (calls == 0) {
                var child = value
                repeat(7) { child = child.getJSONObject("operand") }
                assertEquals("decimal", child.getString("kind"))
                assertEquals("-0.0", child.getString("value"))
            } else {
                val args = value.getJSONArray("arguments")
                assertEquals(63, args.length())
                assertEquals("-0.0", args.getJSONObject(62).getJSONObject("value").getString("value"))
            }
            calls++
            JSONObject().put("applied", false).put("analysis", analysisJson("x = -0.0\n"))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        listOf(nested, wide).forEach {
            analyzer.applyStructure("x = -0.0\n", PythonSourceStructureRequest.ReplaceExpression("revision", "expression", it))
        }
        assertEquals(2, calls)
    }

    @Test
    fun `ordered collection values and foreach transport retain recursive types and duplicate dictionary keys`() = runTest {
        val key = PythonSourceValue.TextLiteral("ready:🙂")
        val value = PythonSourceValue.DictionaryLiteral(listOf(
            PythonSourceDictionaryEntry(key, PythonSourceValue.ListLiteral(listOf(
                PythonSourceValue.TupleLiteral(listOf(PythonSourceValue.DecimalLiteral(-0.0))),
            ))),
            PythonSourceDictionaryEntry(key, PythonSourceValue.ItemAccess(PythonSourceValue.Reference("items"),
                PythonSourceValue.TupleLiteral(listOf(PythonSourceValue.IntegerLiteral(1), PythonSourceValue.IntegerLiteral(2))))),
        ))
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            val request = JSONObject(arguments.last())
            val serialized = if (calls++ == 0) {
                val template = request.getJSONObject("template")
                assertEquals("for_each", template.getString("kind"))
                assertEquals("item", template.getString("name"))
                template.getJSONObject("iterable")
            } else {
                assertEquals("replace_expression", request.getString("operation"))
                assertEquals("statement/0/expression/iterable", request.getString("field_id"))
                request.getJSONObject("value")
            }
            assertEquals("dictionary", serialized.getString("kind"))
            val entries = serialized.getJSONArray("entries")
            assertEquals(2, entries.length())
            repeat(entries.length()) { assertEquals("ready:🙂", entries.getJSONObject(it).getJSONObject("key").getString("value")) }
            val list = entries.getJSONObject(0).getJSONObject("value")
            assertEquals("list", list.getString("kind"))
            val tuple = list.getJSONArray("items").getJSONObject(0)
            assertEquals("tuple", tuple.getString("kind"))
            assertEquals("-0.0", tuple.getJSONArray("items").getJSONObject(0).getString("value"))
            val access = entries.getJSONObject(1).getJSONObject("value")
            assertEquals("item_access", access.getString("kind"))
            assertEquals("items", access.getJSONObject("collection").getString("name"))
            assertEquals(2, access.getJSONObject("key").getJSONArray("items").length())
            JSONObject().put("applied", false).put("analysis", analysisJson("# exact\n"))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        analyzer.applyStructure("# exact\n", PythonSourceStructureRequest.Insert("revision", "statement", null,
            PythonSourceTemplate.ForEach("item", value)))
        analyzer.applyStructure("# exact\n", PythonSourceStructureRequest.ReplaceExpression("revision",
            "statement/0/expression/iterable", value))
        assertEquals(2, calls)
    }

    @Test
    fun `collection projection reopens typed dictionary entries tuple keys and empty lists`() = runTest {
        val text = "{'same': [], 'same': items[(-0.0,)]}"
        val source = "value = $text\r\n"
        val span = PythonSourceSpan(source.indexOf(text), source.indexOf(text) + text.length)
        val lookup = JSONObject().put("kind", "item_access")
            .put("collection", JSONObject().put("kind", "reference").put("name", "items"))
            .put("key", JSONObject().put("kind", "tuple").put("items", JSONArray()
                .put(JSONObject().put("kind", "decimal").put("value", "-0.0"))))
        val value = JSONObject().put("kind", "dictionary").put("entries", JSONArray()
            .put(JSONObject().put("key", JSONObject().put("kind", "text").put("value", "same"))
                .put("value", JSONObject().put("kind", "list").put("items", JSONArray())))
            .put(JSONObject().put("key", JSONObject().put("kind", "text").put("value", "same"))
                .put("value", lookup)))
        val expression = JSONObject().put("id", "statement/0/expression/value")
            .put("span", JSONObject().put("start", span.start).put("end", span.end))
            .put("source_text", text).put("value", value)
        val statement = statementJson("statement/0", "Assign", "value", source.length)
            .put("expressions", JSONArray().put(expression))
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            analysisJson(source).put("statements", JSONArray().put(statement)).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        val projected = analyzer.analyze(source).statements.single().expressions.single()
        assertEquals(span, projected.span)
        assertEquals(text, projected.sourceText)
        assertEquals(PythonSourceValue.DictionaryLiteral(listOf(
            PythonSourceDictionaryEntry(PythonSourceValue.TextLiteral("same"), PythonSourceValue.ListLiteral(emptyList())),
            PythonSourceDictionaryEntry(PythonSourceValue.TextLiteral("same"),
                PythonSourceValue.ItemAccess(PythonSourceValue.Reference("items"),
                    PythonSourceValue.TupleLiteral(listOf(PythonSourceValue.DecimalLiteral(-0.0))))),
        )), projected.value)
        val negativeZero = ((projected.value as PythonSourceValue.DictionaryLiteral).entries.last().value as
            PythonSourceValue.ItemAccess).key as PythonSourceValue.TupleLiteral
        assertEquals(Long.MIN_VALUE, (negativeZero.items.single() as PythonSourceValue.DecimalLiteral).value.toRawBits())
    }

    @Test
    fun `collection budgets count keys values item access and cyclic lists before transport`() = runTest {
        val leaf = PythonSourceValue.NoneLiteral
        var depthEight: PythonSourceValue = leaf
        repeat(7) { depthEight = PythonSourceValue.TupleLiteral(listOf(depthEight)) }
        val dictionary = PythonSourceValue.DictionaryLiteral(List(31) {
            PythonSourceDictionaryEntry(PythonSourceValue.IntegerLiteral(it.toLong()),
                if (it == 30) PythonSourceValue.ListLiteral(listOf(leaf)) else leaf)
        })
        val valid = listOf(PythonSourceValue.ListLiteral(List(63) { leaf }),
            PythonSourceValue.TupleLiteral(List(63) { leaf }), dictionary, depthEight,
            PythonSourceValue.ItemAccess(PythonSourceValue.ListLiteral(List(61) { leaf }), PythonSourceValue.IntegerLiteral(-1)))
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            calls++
            JSONObject().put("applied", false).put("analysis", analysisJson(""))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        valid.forEach {
            analyzer.applyStructure("", PythonSourceStructureRequest.ReplaceExpression("revision", "field", it))
        }
        assertEquals(valid.size, calls)
        val cyclicItems = mutableListOf<PythonSourceValue>()
        val cyclic = PythonSourceValue.ListLiteral(cyclicItems)
        cyclicItems.add(cyclic)
        val invalid = listOf(
            PythonSourceValue.ListLiteral(List(64) { leaf }), PythonSourceValue.TupleLiteral(List(64) { leaf }),
            PythonSourceValue.DictionaryLiteral(List(32) { PythonSourceDictionaryEntry(leaf, leaf) }),
            PythonSourceValue.ItemAccess(PythonSourceValue.ListLiteral(List(63) { leaf }), leaf),
            PythonSourceValue.ListLiteral(listOf(depthEight)), cyclic,
        )
        invalid.forEach {
            try {
                analyzer.applyStructure("", PythonSourceStructureRequest.ReplaceExpression("revision", "field", it))
                throw AssertionError("Oversized or cyclic collections must be rejected")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().isNotEmpty())
            }
        }
        assertEquals(valid.size, calls)
    }

    @Test
    fun `operation values transport typed fresh observations and dynamic wait durations without generated code`() = runTest {
        val observedX = PythonSourceValue.ItemAccess(PythonSourceValue.EntryResult("group"), PythonSourceValue.TextLiteral("x"))
        val seconds = PythonSourceValue.Binary(PythonSourceValue.Setting("timeout"), "+",
            PythonSourceValue.FunctionCall("extra_seconds"))
        val wait = PythonSourceValue.WaitValue(PythonSourceValue.TextCheck("start", 90), seconds)
        val templates = listOf(PythonSourceTemplate.DelayValue(seconds), PythonSourceTemplate.ReportValue(observedX),
            PythonSourceTemplate.ValueIf(wait))
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            val request = JSONObject(arguments.last())
            assertEquals("insert", request.getString("operation"))
            val template = request.getJSONObject("template")
            when (calls++) {
                0 -> {
                    assertEquals("delay_value", template.getString("kind"))
                    val duration = template.getJSONObject("value")
                    assertEquals("binary", duration.getString("kind"))
                    assertEquals("timeout", duration.getJSONObject("left").getString("key"))
                    assertEquals("extra_seconds", duration.getJSONObject("right").getString("name"))
                }
                1 -> {
                    val lookup = template.getJSONObject("value")
                    assertEquals("item_access", lookup.getString("kind"))
                    assertEquals("entry_result", lookup.getJSONObject("collection").getString("kind"))
                    assertEquals("group", lookup.getJSONObject("collection").getString("binding"))
                    assertEquals("x", lookup.getJSONObject("key").getString("value"))
                }
                2 -> {
                    val serialized = template.getJSONObject("value")
                    assertEquals("wait_value", serialized.getString("kind"))
                    assertEquals("text_check", serialized.getJSONObject("detection").getString("kind"))
                    assertEquals(90, serialized.getJSONObject("detection").getInt("min_similarity"))
                    assertEquals("binary", serialized.getJSONObject("timeout").getString("kind"))
                    assertTrue(template.getBoolean("include_else"))
                }
            }
            assertFalse(request.has("entry_results"))
            JSONObject().put("applied", false).put("analysis", analysisJson("# exact\n"))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        templates.forEach { analyzer.applyStructure("# exact\n",
            PythonSourceStructureRequest.Insert("revision", "statement/0/body", null, it)) }
        assertEquals(3, calls)
    }

    @Test
    fun `projected operation inputs carry parser owned fresh scope and reopen dynamic wait children`() = runTest {
        val text = "macro.wait_for(lambda: macro.detect_image('ready'), timeout=group.entry_result['timeout'])"
        val source = "observed = $text\r\n"
        val span = PythonSourceSpan(source.indexOf(text), source.indexOf(text) + text.length)
        val entries = JSONArray().put(JSONObject().put("binding", "group").put("label", "Fresh:🙂"))
        val timeout = JSONObject().put("kind", "item_access")
            .put("collection", JSONObject().put("kind", "entry_result").put("binding", "group"))
            .put("key", JSONObject().put("kind", "text").put("value", "timeout"))
        val value = JSONObject().put("kind", "wait_value")
            .put("detection", JSONObject().put("kind", "image_check").put("target_id", "ready"))
            .put("timeout", timeout)
        val expression = JSONObject().put("id", "statement/0/body/0/expression/value")
            .put("span", JSONObject().put("start", span.start).put("end", span.end))
            .put("source_text", text).put("value", value).put("entry_results", entries)
        val child = statementJson("statement/0/body/0", "Assign", "observed", source.length)
            .put("expressions", JSONArray().put(expression))
        val body = JSONObject().put("id", "statement/0/body").put("label", "Body")
            .put("entry_results", entries).put("statements", JSONArray().put(child))
        val statement = statementJson("statement/0", "If", "if group.allowed", source.length)
            .put("blocks", JSONArray().put(body))
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            analysisJson(source).put("statements", JSONArray().put(statement)).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        val analysis = analyzer.analyze(source)
        val block = analysis.statements.single().blocks.single()
        assertEquals(listOf(PythonSourceEntryResult("group", "Fresh:🙂")), block.entryResults)
        assertTrue(block.imageResults.isEmpty())
        val projected = block.statements.single().expressions.single()
        assertEquals(block.entryResults, projected.entryResults)
        assertEquals(PythonSourceValue.WaitValue(PythonSourceValue.ImageCheck("ready"),
            PythonSourceValue.ItemAccess(PythonSourceValue.EntryResult("group"), PythonSourceValue.TextLiteral("timeout"))), projected.value)
        assertEquals(span, projected.span)
        assertEquals(text, projected.sourceText)
        assertTrue(analysis.rootBlock!!.entryResults.isEmpty())
    }

    @Test
    fun `dynamic waits share full tree budgets and reject arbitrary checks before transport`() = runTest {
        val check = PythonSourceValue.ImageCheck("ready")
        var deepest: PythonSourceValue = PythonSourceValue.Reference("timeout")
        repeat(6) { deepest = PythonSourceValue.Unary("+", deepest) }
        val valid = listOf(PythonSourceValue.WaitValue(check, deepest),
            PythonSourceValue.WaitValue(check, PythonSourceValue.FunctionCall("seconds",
                List(61) { PythonSourceArgument(PythonSourceValue.NoneLiteral) })))
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            calls++
            JSONObject().put("applied", false).put("analysis", analysisJson(""))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        valid.forEach { analyzer.applyStructure("", PythonSourceStructureRequest.ReplaceExpression("revision", "field", it)) }
        val invalid = listOf(PythonSourceValue.WaitValue(check, PythonSourceValue.Unary("+", deepest)),
            PythonSourceValue.WaitValue(check, PythonSourceValue.FunctionCall("seconds",
                List(62) { PythonSourceArgument(PythonSourceValue.NoneLiteral) })),
            PythonSourceValue.WaitValue(PythonSourceValue.Reference("ready"), PythonSourceValue.IntegerLiteral(2)),
            PythonSourceValue.WaitValue(PythonSourceValue.ImageWait("ready", 2.0), PythonSourceValue.IntegerLiteral(2)))
        invalid.forEach {
            try {
                analyzer.applyStructure("", PythonSourceStructureRequest.ReplaceExpression("revision", "field", it))
                throw AssertionError("Invalid dynamic wait values must be rejected")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().isNotEmpty())
            }
        }
        assertEquals(valid.size, calls)
    }

    @Test
    fun `legacy wait values and conditional templates retain signed zero during JSON transport`() = runTest {
        val condition = PythonSourceImageCondition.Image("a", "ready")
        val values = listOf(PythonSourceValue.ImageWait("ready", -0.0),
            PythonSourceValue.ColorWait("red", -0.0), PythonSourceValue.TextWait("start", -0.0),
            PythonSourceValue.ImagesWait(condition, -0.0))
        val templates = listOf(PythonSourceTemplate.ImageIf("ready", -0.0),
            PythonSourceTemplate.ColorIf("red", -0.0), PythonSourceTemplate.TextIf("start", -0.0),
            PythonSourceTemplate.ImagesIf(condition, -0.0))
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, arguments ->
            val request = JSONObject(arguments.last())
            val wait = request.optJSONObject("value") ?: request.getJSONObject("template")
            assertEquals("-0.0", wait.get("timeout_seconds"))
            assertEquals(Long.MIN_VALUE, wait.getDouble("timeout_seconds").toRawBits())
            calls++
            JSONObject().put("applied", false).put("analysis", analysisJson(""))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        values.forEach { analyzer.applyStructure("", PythonSourceStructureRequest.ReplaceExpression("revision", "field", it)) }
        templates.forEach { analyzer.applyStructure("", PythonSourceStructureRequest.Insert("revision", "statement", null, it)) }
        assertEquals(8, calls)
    }

    @Test
    fun `mutation transport preserves typed item inputs and genuine arithmetic update operators`() = runTest {
        val collection = PythonSourceValue.ItemAccess(PythonSourceValue.Reference("progress"),
            PythonSourceValue.TextLiteral("routes:🙂"))
        val key = PythonSourceValue.TupleLiteral(listOf(PythonSourceValue.IntegerLiteral(1), PythonSourceValue.IntegerLiteral(2)))
        val value = PythonSourceValue.ListLiteral(listOf(PythonSourceValue.DecimalLiteral(-0.0)))
        val target = PythonSourceValue.ItemAccess(collection, key)
        val operators = listOf("+", "-", "*", "/", "//", "%", "**")
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            assertEquals("# exact\r\n", arguments.first())
            val request = JSONObject(arguments.last())
            assertEquals("revision", request.getString("revision"))
            assertEquals("statement", request.getString("block_id"))
            val template = request.getJSONObject("template")
            val item = if (calls == 0) {
                assertEquals(setOf("kind", "collection", "key", "value"), template.keys().asSequence().toSet())
                assertEquals("set_item", template.getString("kind"))
                template
            } else {
                assertEquals(setOf("kind", "target", "operator", "value"), template.keys().asSequence().toSet())
                assertEquals("update", template.getString("kind"))
                assertEquals(operators[calls - 1], template.getString("operator"))
                template.getJSONObject("target").also { assertEquals("item_access", it.getString("kind")) }
            }
            val nested = item.getJSONObject("collection")
            assertEquals("item_access", nested.getString("kind"))
            assertEquals("progress", nested.getJSONObject("collection").getString("name"))
            assertEquals("routes:🙂", nested.getJSONObject("key").getString("value"))
            assertEquals("tuple", item.getJSONObject("key").getString("kind"))
            assertEquals(2, item.getJSONObject("key").getJSONArray("items").length())
            assertEquals("-0.0", template.getJSONObject("value").getJSONArray("items").getJSONObject(0).get("value"))
            calls++
            JSONObject().put("applied", false).put("analysis", analysisJson("# exact\r\n"))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        val templates = listOf(PythonSourceTemplate.SetItem(collection, key, value)) +
            operators.map { PythonSourceTemplate.Update(target, it, value) }
        templates.forEach { analyzer.applyStructure("# exact\r\n",
            PythonSourceStructureRequest.Insert("revision", "statement", null, it)) }
        assertEquals(8, calls)
    }

    @Test
    fun `mutation serialization shares one budget and rejects unsupported targets and operators before transport`() = runTest {
        val leaf = PythonSourceValue.IntegerLiteral(1)
        val reference = PythonSourceValue.Reference("items")
        fun expression(nodes: Int) = PythonSourceValue.FunctionCall("choose", List(nodes - 1) { PythonSourceArgument(leaf) })
        var depthEight: PythonSourceValue = reference
        repeat(7) { depthEight = PythonSourceValue.FunctionCall("choose", listOf(PythonSourceArgument(depthEight))) }
        val bounded = listOf(
            PythonSourceTemplate.SetItem(expression(32), expression(31), leaf),
            PythonSourceTemplate.SetItem(depthEight, leaf, leaf),
            PythonSourceTemplate.Update(reference, "+", expression(63)),
            PythonSourceTemplate.Update(PythonSourceValue.ItemAccess(expression(30), leaf), "+", expression(32)),
        )
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            calls++
            JSONObject().put("applied", false).put("analysis", analysisJson(""))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        bounded.forEach { analyzer.applyStructure("", PythonSourceStructureRequest.Insert("revision", "statement", null, it)) }
        assertEquals(bounded.size, calls)
        val cyclicItems = mutableListOf<PythonSourceValue>()
        val cyclic = PythonSourceValue.ListLiteral(cyclicItems)
        cyclicItems.add(cyclic)
        val invalid = listOf(
            PythonSourceTemplate.SetItem(expression(32), expression(32), leaf),
            PythonSourceTemplate.SetItem(PythonSourceValue.ListLiteral(listOf(depthEight)), leaf, leaf),
            PythonSourceTemplate.SetItem(reference, leaf, cyclic),
            PythonSourceTemplate.Update(reference, "+", expression(64)),
            PythonSourceTemplate.Update(PythonSourceValue.ItemAccess(expression(30), leaf), "+", expression(33)),
            PythonSourceTemplate.Update(PythonSourceValue.ItemAccess(depthEight, leaf), "+", leaf),
            PythonSourceTemplate.Update(leaf, "+", leaf),
            PythonSourceTemplate.Update(PythonSourceValue.EntryResult("group"), "+", leaf),
            PythonSourceTemplate.Update(PythonSourceValue.ListLiteral(emptyList()), "+", leaf),
            PythonSourceTemplate.Update(reference, "and", leaf),
            PythonSourceTemplate.Update(reference, "==", leaf),
            PythonSourceTemplate.Update(reference, "+=", leaf),
            PythonSourceTemplate.Update(reference, "\nraise RuntimeError()", leaf),
        )
        invalid.forEach { template ->
            try {
                analyzer.applyStructure("", PythonSourceStructureRequest.Insert("revision", "statement", null, template))
                throw AssertionError("Expected mutation validation rejection for $template")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().isNotEmpty())
            }
        }
        assertEquals("Rejected mutations must not reach the backend", bounded.size, calls)
    }

    @Test
    fun `mutation child projection and exact replacement retain parser owned paths and fresh scope metadata`() = runTest {
        val source = "résumé['last'] += 1  # 🙂 exact\r\n"
        val values = listOf(
            Triple("target/collection", "résumé", JSONObject().put("kind", "reference").put("name", "résumé")),
            Triple("target/key", "'last'", JSONObject().put("kind", "text").put("value", "last")),
            Triple("value", "1", JSONObject().put("kind", "int").put("value", 1)),
        )
        val expressions = JSONArray(values.map { (path, text, value) ->
            JSONObject().put("id", "statement/0/expression/$path").put("source_text", text).put("value", value)
                .put("span", JSONObject().put("start", source.indexOf(text)).put("end", source.indexOf(text) + text.length))
                .put("entry_results", JSONArray().put(JSONObject().put("binding", "group").put("label", "Ready")))
        })
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            if (calls++ == 0) {
                assertEquals("analyze_source", function)
                analysisJson(source).put("statements", JSONArray().put(
                    statementJson("statement/0", "AugAssign", "Update item", source.length).put("expressions", expressions),
                )).toString()
            } else {
                assertEquals("apply_structure", function)
                val request = JSONObject(arguments.last())
                assertEquals("replace_expression", request.getString("operation"))
                assertEquals("statement/0/expression/target/key", request.getString("field_id"))
                assertEquals("entry_result", request.getJSONObject("value").getString("kind"))
                assertEquals("group", request.getJSONObject("value").getString("binding"))
                JSONObject().put("applied", false).put("analysis", analysisJson(source))
                    .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
            }
        }, UnconfinedTestDispatcher(testScheduler))
        val projected = analyzer.analyze(source).statements.single().expressions
        assertEquals(values.map { "statement/0/expression/${it.first}" }, projected.map { it.id })
        assertEquals(values.map { it.second }, projected.map { it.sourceText })
        assertEquals(listOf(PythonSourceValue.Reference("résumé"), PythonSourceValue.TextLiteral("last"),
            PythonSourceValue.IntegerLiteral(1)), projected.map { it.value })
        projected.forEach { assertEquals(listOf(PythonSourceEntryResult("group", "Ready")), it.entryResults) }
        analyzer.applyStructure(source, PythonSourceStructureRequest.ReplaceExpression("revision",
            projected[1].id, PythonSourceValue.EntryResult("group")))
        assertEquals(2, calls)
    }

    @Test
    fun `function parameter projection retains exact interior defaults and outer fresh scope`() = runTest {
        val source = "def helper( value=1, items=[] ):\r\n    return value  # 🙂 exact\r\n"
        val text = " value=1, items=[] "
        val field = JSONObject().put("id", "statement/0/parameters").put("source_text", text)
            .put("span", JSONObject().put("start", source.indexOf(text)).put("end", source.indexOf(text) + text.length))
            .put("parameters", JSONArray()
                .put(JSONObject().put("name", "value").put("default", JSONObject().put("kind", "int").put("value", 1)))
                .put(JSONObject().put("name", "items").put("default", JSONObject().put("kind", "list").put("items", JSONArray()))))
            .put("entry_results", JSONArray().put(JSONObject().put("binding", "group").put("label", "Ready")))
        val statement = statementJson("statement/0", "FunctionDef", "def helper", source.length)
            .put("function_parameters", field)
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("analyze_source", function)
            assertEquals(listOf(source), arguments)
            analysisJson(source).put("statements", JSONArray().put(statement)).toString()
        }, UnconfinedTestDispatcher(testScheduler))

        val projected = analyzer.analyze(source).statements.single().functionParameters!!
        assertEquals("statement/0/parameters", projected.id)
        assertEquals(text, projected.sourceText)
        assertEquals(text, source.substring(projected.span.start, projected.span.end))
        assertEquals(listOf(PythonSourceParameter("value", PythonSourceValue.IntegerLiteral(1)),
            PythonSourceParameter("items", PythonSourceValue.ListLiteral(emptyList()))), projected.parameters)
        assertEquals(listOf(PythonSourceEntryResult("group", "Ready")), projected.entryResults)

        statement.put("function_parameters", JSONObject.NULL)
        assertNull(analyzer.analyze(source).statements.single().functionParameters)
        statement.remove("function_parameters")
        assertNull(analyzer.analyze(source).statements.single().functionParameters)
    }

    @Test
    fun `function parameter edits serialize ordered defaults empty signatures and exact field identity`() = runTest {
        val source = "def helper(value=1):\n    return value\n"
        val requests = mutableListOf<JSONObject>()
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            assertEquals(source, arguments.first())
            requests.add(JSONObject(arguments.last()))
            JSONObject().put("applied", false).put("analysis", analysisJson(source))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        val parameters = listOf(
            PythonSourceParameter("required"),
            PythonSourceParameter("fresh", PythonSourceValue.EntryResult("group")),
            PythonSourceParameter("adjustment", PythonSourceValue.DecimalLiteral(-0.0)),
            PythonSourceParameter("items", PythonSourceValue.ListLiteral(listOf(PythonSourceValue.IntegerLiteral(2)))),
        )
        analyzer.applyStructure(source, PythonSourceStructureRequest.ReplaceParameters("current", "statement/0/parameters", parameters))
        analyzer.applyStructure(source, PythonSourceStructureRequest.ReplaceParameters("current", "statement/0/parameters", emptyList()))
        assertEquals(2, requests.size)
        requests.forEach { request ->
            assertEquals("replace_parameters", request.getString("operation"))
            assertEquals("current", request.getString("revision"))
            assertEquals("statement/0/parameters", request.getString("field_id"))
            assertFalse("No caller-supplied source range is accepted", request.has("span"))
        }
        val serialized = requests[0].getJSONArray("parameters")
        assertEquals(4, serialized.length())
        assertFalse(serialized.getJSONObject(0).has("default"))
        assertEquals("entry_result", serialized.getJSONObject(1).getJSONObject("default").getString("kind"))
        assertEquals("group", serialized.getJSONObject(1).getJSONObject("default").getString("binding"))
        assertEquals("-0.0", serialized.getJSONObject(2).getJSONObject("default").getString("value"))
        assertEquals("list", serialized.getJSONObject(3).getJSONObject("default").getString("kind"))
        assertEquals(0, requests[1].getJSONArray("parameters").length())
    }

    @Test
    fun `function parameter transports share default budgets depth and parameter count bounds`() = runTest {
        val leaf = PythonSourceValue.IntegerLiteral(1)
        fun value(nodes: Int) = PythonSourceValue.FunctionCall("choose", List(nodes - 1) { PythonSourceArgument(leaf) })
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            calls++
            JSONObject().put("applied", false).put("analysis", analysisJson(""))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        suspend fun edit(parameters: List<PythonSourceParameter>) = analyzer.applyStructure("",
            PythonSourceStructureRequest.ReplaceParameters("revision", "statement/0/parameters", parameters))
        val countBound = List(64) { PythonSourceParameter("value$it") }
        val budgetBound = listOf(PythonSourceParameter("first", value(33)), PythonSourceParameter("second", value(31)))
        var depthEight: PythonSourceValue = PythonSourceValue.Reference("value")
        repeat(7) { depthEight = PythonSourceValue.FunctionCall("choose", listOf(PythonSourceArgument(depthEight))) }
        edit(countBound)
        edit(budgetBound)
        edit(listOf(PythonSourceParameter("value", depthEight)))
        val recursiveItems = mutableListOf<PythonSourceValue>()
        val cyclic = PythonSourceValue.ListLiteral(recursiveItems).also { recursiveItems.add(it) }
        val invalid = listOf(
            countBound + PythonSourceParameter("excess"),
            listOf(PythonSourceParameter("first", value(33)), PythonSourceParameter("second", value(32))),
            listOf(PythonSourceParameter("value", PythonSourceValue.FunctionCall("choose", listOf(PythonSourceArgument(depthEight))))),
            listOf(PythonSourceParameter("value", cyclic)),
        )
        invalid.forEach { parameters ->
            try {
                edit(parameters)
                throw AssertionError("Expected bounded function parameter rejection")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().isNotEmpty())
            }
        }
        assertEquals("Rejected parameter edits must not reach the backend", 3, calls)

        val projectedDefaults = JSONArray()
            .put(JSONObject().put("name", "first").put("default", JSONObject().put("kind", "list")
                .put("items", JSONArray(List(32) { JSONObject().put("kind", "int").put("value", 1) }))))
            .put(JSONObject().put("name", "second").put("default", JSONObject().put("kind", "list")
                .put("items", JSONArray(List(31) { JSONObject().put("kind", "int").put("value", 1) }))))
        val field = JSONObject().put("id", "statement/0/parameters").put("source_text", "")
            .put("span", JSONObject().put("start", 0).put("end", 0)).put("parameters", projectedDefaults)
        val projectionAnalyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            analysisJson("").put("statements", JSONArray().put(
                statementJson("statement/0", "FunctionDef", "helper", 0).put("function_parameters", field),
            )).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        try {
            projectionAnalyzer.analyze("")
            throw AssertionError("Expected projected defaults to share one budget")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().isNotEmpty())
        }
    }

    @Test
    fun `method values project receiver chains arguments and fresh metadata on exact source fields`() = runTest {
        val source = "queue.copy().append(2, label='ready')  # 🙂 exact\r\n"
        val receiver = JSONObject().put("kind", "method_call").put("receiver", JSONObject()
            .put("kind", "reference").put("name", "queue")).put("method", "copy")
        val arguments = JSONArray().put(JSONObject().put("value", JSONObject().put("kind", "int").put("value", 2)))
            .put(JSONObject().put("name", "label").put("value", JSONObject().put("kind", "text").put("value", "ready")))
        val method = JSONObject().put("kind", "method_call").put("receiver", receiver).put("method", "append")
            .put("arguments", arguments)
        val inputs = listOf(
            Triple("call", "queue.copy().append(2, label='ready')", method),
            Triple("receiver", "queue.copy()", receiver),
            Triple("argument/0", "2", JSONObject().put("kind", "int").put("value", 2)),
            Triple("keyword/label", "'ready'", JSONObject().put("kind", "text").put("value", "ready")),
        )
        val expressions = JSONArray(inputs.map { (path, text, value) ->
            JSONObject().put("id", "statement/0/expression/$path").put("source_text", text).put("value", value)
                .put("span", JSONObject().put("start", source.indexOf(text)).put("end", source.indexOf(text) + text.length))
                .put("entry_results", JSONArray().put(JSONObject().put("binding", "group").put("label", "Ready")))
        })
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, args ->
            if (calls++ == 0) {
                assertEquals("analyze_source", function)
                analysisJson(source).put("statements", JSONArray().put(statementJson("statement/0", "Expr", "append", source.length)
                    .put("expressions", expressions))).toString()
            } else {
                assertEquals("apply_structure", function)
                val request = JSONObject(args.last())
                assertEquals("replace_expression", request.getString("operation"))
                assertEquals("statement/0/expression/call", request.getString("field_id"))
                val value = request.getJSONObject("value")
                assertEquals("method_call", value.getString("kind"))
                assertEquals("extend", value.getString("method"))
                assertEquals("copy", value.getJSONObject("receiver").getString("method"))
                assertEquals("label", value.getJSONArray("arguments").getJSONObject(1).getString("name"))
                JSONObject().put("applied", false).put("analysis", analysisJson(source))
                    .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
            }
        }, UnconfinedTestDispatcher(testScheduler))
        val fields = analyzer.analyze(source).statements.single().expressions
        assertEquals(inputs.map { "statement/0/expression/${it.first}" }, fields.map { it.id })
        val projected = fields[0].value as PythonSourceValue.MethodCall
        assertEquals("append", projected.method)
        assertEquals(PythonSourceValue.MethodCall(PythonSourceValue.Reference("queue"), "copy"), projected.receiver)
        assertEquals(listOf(PythonSourceArgument(PythonSourceValue.IntegerLiteral(2)),
            PythonSourceArgument(PythonSourceValue.TextLiteral("ready"), "label")), projected.arguments)
        fields.forEach { assertEquals(listOf(PythonSourceEntryResult("group", "Ready")), it.entryResults) }
        analyzer.applyStructure(source, PythonSourceStructureRequest.ReplaceExpression("revision", fields[0].id,
            projected.copy(method = "extend")))
        assertEquals(2, calls)
    }

    @Test
    fun `method templates serialize ordinary receiver and ordered arguments with empty calls retained`() = runTest {
        val requests = mutableListOf<JSONObject>()
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, args ->
            assertEquals("apply_structure", function)
            requests.add(JSONObject(args.last()).getJSONObject("template"))
            JSONObject().put("applied", false).put("analysis", analysisJson(""))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        val templates = listOf(
            PythonSourceTemplate.MethodCall(PythonSourceValue.Reference("items"), "clear"),
            PythonSourceTemplate.MethodCall(PythonSourceValue.EntryResult("group"), "get", listOf(
                PythonSourceArgument(PythonSourceValue.TextLiteral("x")),
                PythonSourceArgument(PythonSourceValue.IntegerLiteral(4), "default"),
            )),
            PythonSourceTemplate.MethodCall(PythonSourceValue.TextLiteral(" READY "), "macro"),
        )
        templates.forEach { analyzer.applyStructure("", PythonSourceStructureRequest.Insert("revision", "statement", null, it)) }
        assertEquals(3, requests.size)
        assertTrue(requests.all { it.getString("kind") == "method_call" })
        assertEquals("reference", requests[0].getJSONObject("receiver").getString("kind"))
        assertFalse(requests[0].has("arguments"))
        assertEquals("entry_result", requests[1].getJSONObject("receiver").getString("kind"))
        assertEquals("group", requests[1].getJSONObject("receiver").getString("binding"))
        assertFalse(requests[1].getJSONArray("arguments").getJSONObject(0).has("name"))
        assertEquals("default", requests[1].getJSONArray("arguments").getJSONObject(1).getString("name"))
        assertEquals("macro", requests[2].getString("method"))
    }

    @Test
    fun `method transports count root receiver and inputs together and reject excessive depth and cycles`() = runTest {
        val leaf = PythonSourceValue.IntegerLiteral(1)
        fun value(nodes: Int) = PythonSourceValue.FunctionCall("choose", List(nodes - 1) { PythonSourceArgument(leaf) })
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            calls++
            JSONObject().put("applied", false).put("analysis", analysisJson(""))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        suspend fun edit(method: PythonSourceValue.MethodCall) = analyzer.applyStructure("",
            PythonSourceStructureRequest.ReplaceExpression("revision", "statement/0/expression/call", method))
        val bounded = PythonSourceValue.MethodCall(value(31), "append", listOf(PythonSourceArgument(value(32))))
        edit(bounded)
        edit(PythonSourceValue.MethodCall(PythonSourceValue.Reference("items"), "append", List(62) { PythonSourceArgument(leaf) }))
        var depthEight: PythonSourceValue = PythonSourceValue.Reference("items")
        repeat(7) { depthEight = PythonSourceValue.MethodCall(depthEight, "copy") }
        edit(depthEight as PythonSourceValue.MethodCall)
        val recursiveItems = mutableListOf<PythonSourceValue>()
        val cyclic = PythonSourceValue.ListLiteral(recursiveItems).also { recursiveItems.add(it) }
        val invalid = listOf(
            bounded.copy(receiver = value(32)),
            bounded.copy(arguments = listOf(PythonSourceArgument(value(33)))),
            PythonSourceValue.MethodCall(PythonSourceValue.Reference("items"), "append", List(63) { PythonSourceArgument(leaf) }),
            PythonSourceValue.MethodCall(PythonSourceValue.Reference("items"), "append", List(65) { PythonSourceArgument(leaf) }),
            PythonSourceValue.MethodCall(depthEight, "copy"),
            PythonSourceValue.MethodCall(cyclic, "copy"),
        )
        invalid.forEach { method ->
            try {
                edit(method)
                throw AssertionError("Expected bounded method rejection")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().isNotEmpty())
            }
        }
        try {
            analyzer.applyStructure("", PythonSourceStructureRequest.Insert("revision", "statement", null,
                PythonSourceTemplate.MethodCall(value(32), "append", listOf(PythonSourceArgument(value(32))))))
            throw AssertionError("Expected action method to count its receiver and arguments together")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().isNotEmpty())
        }
        assertEquals("Rejected methods must not reach the backend", 3, calls)

        val method = JSONObject().put("kind", "method_call").put("method", "append")
            .put("receiver", JSONObject().put("kind", "reference").put("name", "items"))
            .put("arguments", JSONArray(List(63) { JSONObject().put("value", JSONObject().put("kind", "int").put("value", 1)) }))
        val expression = JSONObject().put("id", "statement/0/expression/call").put("source_text", "")
            .put("span", JSONObject().put("start", 0).put("end", 0)).put("value", method)
        val projectionAnalyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            analysisJson("").put("statements", JSONArray().put(statementJson("statement/0", "Expr", "append", 0)
                .put("expressions", JSONArray().put(expression)))).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        try {
            projectionAnalyzer.analyze("")
            throw AssertionError("Expected projected method to count its root receiver and arguments")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().isNotEmpty())
        }
    }

    @Test
    fun `standalone waits transport immediate mixed predicates and dynamic timeout without source generation`() = runTest {
        val source = "# 🙂 preserve exactly\r\nraise RuntimeError('never executed')\r\n"
        val condition = PythonSourceImageCondition.All(listOf(
            PythonSourceImageCondition.Image("ready", "ready image"),
            PythonSourceImageCondition.Not(PythonSourceImageCondition.Color("red", "red pixel", threshold = 7)),
        ))
        val checks = listOf(
            PythonSourceValue.ImageCheck("ready"), PythonSourceValue.ColorCheck("red", threshold = 7),
            PythonSourceValue.TextCheck("start", minSimilarity = 90), PythonSourceValue.ImagesCheck(condition),
            PythonSourceValue.FunctionCall("ready", listOf(
                PythonSourceArgument(PythonSourceValue.Setting("mode")),
                PythonSourceArgument(PythonSourceValue.IntegerLiteral(2), "attempt"),
            )),
        )
        val timeout = PythonSourceValue.Binary(PythonSourceValue.Setting("seconds"), "+", PythonSourceValue.IntegerLiteral(1))
        val templates = mutableListOf<JSONObject>()
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, arguments ->
            assertEquals("apply_structure", function)
            assertEquals(source, arguments.first())
            val request = JSONObject(arguments.last())
            assertEquals("captured-revision", request.getString("revision"))
            assertEquals("statement/0/body", request.getString("block_id"))
            assertEquals("statement/0/body/1", request.getString("before_statement_id"))
            templates += request.getJSONObject("template")
            JSONObject().put("applied", false).put("analysis", analysisJson(source))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        checks.forEach { analyzer.applyStructure(source, PythonSourceStructureRequest.Insert(
            "captured-revision", "statement/0/body", "statement/0/body/1", PythonSourceTemplate.WaitForValue(it, timeout))) }
        assertEquals(listOf("image_check", "color_check", "text_check", "images_check", "function_call"),
            templates.map { it.getJSONObject("detection").getString("kind") })
        templates.forEach { template ->
            assertEquals(setOf("kind", "detection", "timeout"), template.keys().asSequence().toSet())
            assertEquals("wait_for_value", template.getString("kind"))
            val seconds = template.getJSONObject("timeout")
            assertEquals("binary", seconds.getString("kind"))
            assertEquals("seconds", seconds.getJSONObject("left").getString("key"))
            assertEquals(1, seconds.getJSONObject("right").getInt("value"))
        }
        val group = templates[3].getJSONObject("detection").getJSONObject("condition")
        assertEquals("all", group.getString("kind"))
        assertEquals("not", group.getJSONArray("children").getJSONObject(1).getString("kind"))
        assertEquals("red", group.getJSONArray("children").getJSONObject(1).getJSONObject("child").getString("alias"))
        val helperArguments = templates[4].getJSONObject("detection").getJSONArray("arguments")
        assertFalse(helperArguments.getJSONObject(0).has("name"))
        assertEquals("mode", helperArguments.getJSONObject(0).getJSONObject("value").getString("key"))
        assertEquals("attempt", helperArguments.getJSONObject(1).getString("name"))
    }

    @Test
    fun `standalone waits reject nested waits and retain the shared wait tree budget before transport`() = runTest {
        val timeout = PythonSourceValue.IntegerLiteral(2)
        val image = PythonSourceValue.ImageCheck("ready")
        val condition = PythonSourceImageCondition.Image("ready", "ready")
        val boundedHelper = PythonSourceValue.FunctionCall("ready", List(61) { PythonSourceArgument(PythonSourceValue.NoneLiteral) })
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            calls++
            JSONObject().put("applied", false).put("analysis", analysisJson(""))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        analyzer.applyStructure("", PythonSourceStructureRequest.Insert("revision", "statement", null,
            PythonSourceTemplate.WaitForValue(boundedHelper, timeout)))
        val invalid = listOf(
            PythonSourceValue.ImageWait("ready", 5.0), PythonSourceValue.ImagesWait(condition, 5.0),
            PythonSourceValue.WaitValue(image, timeout), PythonSourceValue.HelperWait("ready", timeout),
            PythonSourceValue.Reference("ready"), PythonSourceValue.BooleanLiteral(true),
            PythonSourceValue.Binary(image, "and", image),
            boundedHelper.copy(arguments = boundedHelper.arguments + PythonSourceArgument(PythonSourceValue.NoneLiteral)),
        )
        invalid.forEach { detection ->
            try {
                analyzer.applyStructure("", PythonSourceStructureRequest.Insert("revision", "statement", null,
                    PythonSourceTemplate.WaitForValue(detection, timeout)))
                throw AssertionError("Expected standalone wait predicate or budget rejection")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().isNotEmpty())
            }
        }
        assertEquals("Invalid standalone waits must not reach the backend", 1, calls)
    }

    @Test
    fun `helper waits and execution groups transport captured callbacks and inline predicates as distinct data`() = runTest {
        val source = "# Never execute source in transport\nraise RuntimeError('untrusted')\n"
        val timeout = PythonSourceValue.Binary(PythonSourceValue.Setting("seconds"), "+", PythonSourceValue.IntegerLiteral(1))
        val templates = listOf(
            PythonSourceTemplate.HelperWait("ready", timeout),
            PythonSourceTemplate.HelperExecutionGroup("Ready ' 🙂\ncheck", "cancel", "ready"),
            PythonSourceTemplate.Assign("observed", PythonSourceValue.HelperWait("ready", timeout)),
            PythonSourceTemplate.ValueIf(PythonSourceValue.WaitValue(PythonSourceValue.FunctionCall("ready", listOf(
                PythonSourceArgument(PythonSourceValue.Setting("points")),
                PythonSourceArgument(PythonSourceValue.IntegerLiteral(2), "limit"),
            )), timeout)),
        )
        val requests = mutableListOf<JSONObject>()
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, args ->
            assertEquals("apply_structure", function)
            assertEquals(source, args.first())
            val request = JSONObject(args.last())
            assertEquals("exact-revision", request.getString("revision"))
            assertEquals("statement/0/body", request.getString("block_id"))
            requests.add(request.getJSONObject("template"))
            JSONObject().put("applied", false).put("analysis", analysisJson(source))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        templates.forEach { analyzer.applyStructure(source,
            PythonSourceStructureRequest.Insert("exact-revision", "statement/0/body", null, it)) }
        assertEquals(listOf("helper_wait", "helper_execution_group", "assign", "value_if"), requests.map { it.getString("kind") })
        assertEquals("ready", requests[0].getString("name"))
        assertEquals("binary", requests[0].getJSONObject("timeout").getString("kind"))
        assertEquals("Ready ' 🙂\ncheck", requests[1].getString("label"))
        assertEquals("cancel", requests[1].getString("policy"))
        assertEquals("ready", requests[1].getString("name"))
        assertEquals("helper_wait", requests[2].getJSONObject("value").getString("kind"))
        val inline = requests[3].getJSONObject("value")
        assertEquals("wait_value", inline.getString("kind"))
        val predicate = inline.getJSONObject("detection")
        assertEquals("function_call", predicate.getString("kind"))
        assertEquals("ready", predicate.getString("name"))
        assertEquals("points", predicate.getJSONArray("arguments").getJSONObject(0).getJSONObject("value").getString("key"))
        assertFalse(predicate.getJSONArray("arguments").getJSONObject(0).has("name"))
        assertEquals("limit", predicate.getJSONArray("arguments").getJSONObject(1).getString("name"))
        assertTrue(requests.all { !it.has("source") && !it.has("entry_results") })
    }

    @Test
    fun `helper source projection retains exact callback inputs and raw allowed scope without image inference`() = runTest {
        val waitText = "macro.wait_for(ready, timeout=seconds)"
        val source = "# 😀\r\n$waitText\r\nwith macro.execution_group('Ready', entry_check=ready) as group:\r\n" +
            "    if group.allowed:\r\n        value = group.entry_result\r\n"
        val entries = JSONArray().put(JSONObject().put("binding", "group").put("label", "Ready"))
        fun expression(id: String, text: String, value: JSONObject, start: Int = source.indexOf(text), scope: JSONArray = JSONArray()) =
            JSONObject().put("id", id).put("source_text", text).put("value", value)
                .put("span", JSONObject().put("start", start).put("end", start + text.length)).put("entry_results", scope)
        val wait = JSONObject().put("kind", "helper_wait").put("name", "ready")
            .put("timeout", JSONObject().put("kind", "reference").put("name", "seconds"))
        val waitExpressions = JSONArray()
            .put(expression("statement/0/expression/wait", waitText, wait))
            .put(expression("statement/0/expression/timeout", "seconds", JSONObject().put("kind", "reference").put("name", "seconds")))
            .put(expression("statement/0/expression/callback", "ready", JSONObject().put("kind", "reference").put("name", "ready")))
        val callbackOffset = source.indexOf("ready", source.indexOf("entry_check="))
        val callback = expression("statement/1/expression/keyword/entry_check", "ready",
            JSONObject().put("kind", "reference").put("name", "ready"), callbackOffset)
        val raw = expression("statement/1/body/0/body/0/expression/value", "group.entry_result",
            JSONObject().put("kind", "entry_result").put("binding", "group"), scope = entries)
        val allowed = JSONObject().put("id", "statement/1/body/0/body").put("label", "Body").put("entry_results", entries)
            .put("statements", JSONArray().put(statementJson("statement/1/body/0/body/0", "Assign", "value", source.length)
                .put("expressions", JSONArray().put(raw))))
        val guard = statementJson("statement/1/body/0", "If", "if group.allowed", source.length)
            .put("blocks", JSONArray().put(allowed))
        val body = JSONObject().put("id", "statement/1/body").put("label", "Body")
            .put("statements", JSONArray().put(guard))
        val group = statementJson("statement/1", "With", "Ready", source.length)
            .put("expressions", JSONArray().put(callback)).put("blocks", JSONArray().put(body))
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { function, _ ->
            assertEquals("analyze_source", function)
            analysisJson(source).put("statements", JSONArray()
                .put(statementJson("statement/0", "Expr", "Wait", source.length).put("expressions", waitExpressions))
                .put(group)).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        val analysis = analyzer.analyze(source)
        val waitFields = analysis.statements[0].expressions
        assertEquals(PythonSourceValue.HelperWait("ready", PythonSourceValue.Reference("seconds")), waitFields[0].value)
        assertEquals(PythonSourceValue.Reference("ready"), waitFields[2].value)
        assertEquals(waitText, waitFields[0].sourceText)
        assertEquals(PythonSourceSpan(source.indexOf(waitText), source.indexOf(waitText) + waitText.length), waitFields[0].span)
        val projectedGroup = analysis.statements[1]
        assertEquals(PythonSourceSpan(callbackOffset, callbackOffset + "ready".length), projectedGroup.expressions.single().span)
        assertTrue(projectedGroup.blocks.single().entryResults.isEmpty())
        val projectedAllowed = projectedGroup.blocks.single().statements.single().blocks.single()
        assertEquals(listOf(PythonSourceEntryResult("group", "Ready")), projectedAllowed.entryResults)
        assertTrue(projectedAllowed.imageResults.isEmpty())
        assertEquals(PythonSourceValue.EntryResult("group"), projectedAllowed.statements.single().expressions.single().value)
    }

    @Test
    fun `helper waits count captured timeout and inline inputs in one bounded tree during transport and projection`() = runTest {
        val leaf = PythonSourceValue.NoneLiteral
        val timeout = PythonSourceValue.FunctionCall("seconds", List(62) { PythonSourceArgument(leaf) })
        val direct = PythonSourceValue.HelperWait("ready", timeout)
        val inline = PythonSourceValue.WaitValue(PythonSourceValue.FunctionCall("ready", List(61) { PythonSourceArgument(leaf) }),
            PythonSourceValue.IntegerLiteral(2))
        var deepest: PythonSourceValue = PythonSourceValue.Reference("seconds")
        repeat(6) { deepest = PythonSourceValue.Unary("+", deepest) }
        var calls = 0
        val analyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            calls++
            JSONObject().put("applied", false).put("analysis", analysisJson(""))
                .put("rejection", "Fixture").put("source_patch", JSONObject.NULL).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        val valid = listOf(direct, inline, PythonSourceValue.HelperWait("ready", deepest))
        valid.forEach { analyzer.applyStructure("", PythonSourceStructureRequest.ReplaceExpression("revision", "field", it)) }
        analyzer.applyStructure("", PythonSourceStructureRequest.Insert("revision", "statement", null,
            PythonSourceTemplate.HelperWait("ready", timeout)))
        val recursiveItems = mutableListOf<PythonSourceValue>()
        val cyclic = PythonSourceValue.ListLiteral(recursiveItems).also { recursiveItems.add(it) }
        val inlinePredicate = inline.detection as PythonSourceValue.FunctionCall
        val invalid = listOf(
            direct.copy(timeout = timeout.copy(arguments = timeout.arguments + PythonSourceArgument(leaf))),
            inline.copy(detection = inlinePredicate.copy(arguments = inlinePredicate.arguments + PythonSourceArgument(leaf))),
            PythonSourceValue.HelperWait("ready", PythonSourceValue.Unary("+", deepest)),
            PythonSourceValue.HelperWait("ready", cyclic),
        )
        invalid.forEach { value ->
            try {
                analyzer.applyStructure("", PythonSourceStructureRequest.ReplaceExpression("revision", "field", value))
                throw AssertionError("Expected helper wait budget rejection")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().isNotEmpty())
            }
        }
        assertEquals("Oversized helper trees must not reach the backend", 4, calls)
        val wideTimeout = JSONObject().put("kind", "function_call").put("name", "seconds")
            .put("arguments", JSONArray(List(63) { JSONObject().put("value", JSONObject().put("kind", "none")) }))
        val value = JSONObject().put("kind", "helper_wait").put("name", "ready").put("timeout", wideTimeout)
        val expression = JSONObject().put("id", "statement/0/expression/wait").put("source_text", "")
            .put("span", JSONObject().put("start", 0).put("end", 0)).put("value", value)
        val projectionAnalyzer = PythonSourceAnalyzer(PythonSourceJsonBackend { _, _ ->
            analysisJson("").put("statements", JSONArray().put(statementJson("statement/0", "Expr", "Wait", 0)
                .put("expressions", JSONArray().put(expression)))).toString()
        }, UnconfinedTestDispatcher(testScheduler))
        try {
            projectionAnalyzer.analyze("")
            throw AssertionError("Expected projected helper waits to share the timeout budget")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().isNotEmpty())
        }
    }

    private fun analysisJson(source: String): JSONObject = JSONObject()
        .put("source", source).put("revision", "revision:$source").put("valid", true)
        .put("diagnostics", JSONArray()).put("statements", JSONArray())
        .put("root_block", JSONObject().put("id", "statement").put("label", "Program")
            .put("can_insert", true).put("insert_rejection", JSONObject.NULL))

    private fun statementJson(id: String, kind: String, title: String, end: Int): JSONObject = JSONObject()
        .put("id", id).put("kind", kind).put("title", title)
        .put("span", JSONObject().put("start", 0).put("end", end))
        .put("fields", JSONArray()).put("blocks", JSONArray())
}
