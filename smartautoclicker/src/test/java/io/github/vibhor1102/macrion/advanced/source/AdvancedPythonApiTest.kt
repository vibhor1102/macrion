/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import io.github.vibhor1102.macrion.resources.ResourceTestUtils
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import kotlinx.serialization.json.*

class AdvancedPythonApiTest {
    private val root = ResourceTestUtils.findRepositoryRoot()
    private val api = AdvancedPythonApi(File(root, "tools/vscode-macrion/typings/macrion/__init__.pyi").readText(),
        File(root, "tools/vscode-macrion/typings/resource-parameters.json").readText())

    private fun at(source: String) = api.cursor(source, source.length)

    @Test fun `shared stub exposes public operations and simplifies nested parameter annotations`() {
        assertTrue(api.members.map { it.name }.containsAll(listOf("tap", "gesture", "detect_image", "detect_text",
            "detect_color", "detect_number", "start_routine", "wait_for", "GroupCancelled", "CapabilityError")))
        assertEquals("tap(x, y=None, duration=None, *, repeat=1, delay_before=0, delay_after=0.1, jitter=0) → bool",
            api.members.single { it.name == "tap" }.signature)
        assertTrue(api.members.single { it.name == "tap" }.documentation.contains("actual pixels"))
        val toast = api.members.single { it.name == "toast" }
        assertEquals("toast(message) → bool", toast.signature)
        assertTrue(toast.documentation.contains("visible delivery"))
        assertTrue(api.members.single { it.name == "tap" }.documentation.contains("jitter=8*layout.scale"))
        val stop = api.members.single { it.name == "stop_macro" }
        assertEquals("stop_macro() → Never", stop.signature)
        assertTrue(stop.documentation.contains("startup"))
        assertTrue(stop.documentation.contains("finally"))
        assertEquals("check_images(images, predicate) → dict[str, TargetMatch | None] | None",
            api.members.single { it.name == "check_images" }.signature)
        assertTrue(api.members.single { it.name == "detect_number" }.signature.endsWith("→ NumberTargetMatch | None"))
        assertTrue(api.members.single { it.name == "detect_text" }.signature.endsWith("→ TextTargetMatch | None"))
        assertFalse(api.members.single { it.name == "GroupCancelled" }.callable)
        assertFalse(api.members.single { it.name == "CapabilityError" }.callable)
        val screen = api.members.single { it.name == "screen" }
        assertFalse(screen.callable)
        for (name in listOf("data_dir", "log_dir", "log_file")) {
            val path = api.members.single { it.name == name }
            assertFalse(path.callable)
            assertEquals("Path", path.signature)
            assertTrue(path.documentation.isNotBlank())
        }
        assertEquals("Screen", screen.signature)
        val clipboard = api.members.single { it.name == "clipboard" }
        assertFalse(clipboard.callable)
        assertEquals("Clipboard", clipboard.signature)
        assertTrue(clipboard.documentation.isNotBlank())
        assertEquals(PythonApiCompletionEdit(6, 8, "screen", 12), screen.completion("macro.sc", 8, 2))
        assertFalse(api.members.any { it.name == "_Macro" })
    }

    @Test fun `member completion matches only the implicit macro receiver`() {
        assertEquals("", at("macro.").prefix)
        assertEquals("det", at("    if macro.det").prefix)
        assertEquals("tap", at("macro . tap").prefix)
        listOf("another_macro.ta", "object.macro.ta", "macro.tap(1, 2)", "macro\n.ta").forEach {
            assertNull(it, at(it).prefix)
        }
    }

    @Test fun `overloaded group hints remain one documented completion while work returns typed handles`() {
        assertEquals(api.members.size, api.members.map { it.name }.distinct().size)
        val group = api.members.single { it.name == "execution_group" }
        assertEquals("execution_group(name, policy=\"wait\", entry_check=None) → ExecutionGroup[None]", group.signature)
        assertTrue(group.documentation.contains("entry_check"))
        assertEquals("execution_group", at("macro.execution_group('Battle', entry_check=").call?.name)
        for (name in listOf("start_routine", "parallel")) {
            val operation = api.members.single { it.name == name }
            assertTrue(operation.signature.endsWith("→ WorkHandle"))
            assertTrue(operation.signature.contains("*args, **kwargs"))
            assertTrue(operation.documentation.contains("WorkHandle"))
        }
        assertEquals("check(predicate) → _Result", api.members.single { it.name == "check" }.signature)
        assertTrue(api.members.single { it.name == "wait_for" }.signature.endsWith("→ _Result | None"))
        assertFalse(api.members.any { it.name in listOf("join", "__enter__", "__exit__") })
    }

    @Test fun `raw screen readers suggest the corresponding owned targets`() {
        for ((name, kind) in listOf("read_text" to "textTargets", "read_string" to "textTargets", "read_number" to "numberTargets")) {
            val resource = at("macro.screen.$name(target='Gol").resource
            assertNotNull(resource)
            assertEquals(kind, resource!!.kind.collection)
            assertEquals("Gol", resource.prefix)
        }
    }

    @Test fun `comments and quoted text do not suggest API members`() {
        listOf("# macro.ta", "'macro.ta", "\"macro.ta", "'''doc\nmacro.ta", "\"\"\"doc\nmacro.ta").forEach {
            assertNull(it, at(it).prefix)
            assertFalse(it, at(it).inCode)
            assertNull(it, at(it).call)
        }
        assertEquals("ta", at("'quoted\\\'macro.ta'\nmacro.ta").prefix)
        assertEquals("ta", at("\"\"\"doc\nmacro.ta\n\"\"\"\nmacro.ta").prefix)
        assertEquals("ta", at("# comment\nmacro.ta").prefix)
    }

    @Test fun `screen searches and templates offer image resources without confusing other receivers`() {
        assertNull(at("macro.screen.capture_template('new name").resource)
        for (source in listOf("macro.screen.find(\"Sta", "macro.screen.find_multi(image='Sta", "macro.screen.template(resource=\"Sta",
                "macro.screen.template_size(image='Sta", "macro.screen.wait(\"Sta")) {
            val resource = at(source).resource
            assertNotNull(source, resource)
            assertEquals("imageTargets", resource!!.kind.collection)
            assertEquals("Sta", resource.prefix)
        }
        for (source in listOf("other.screen.find('Sta", "object.macro.screen.find('Sta", "macro.other.find('Sta")) {
            assertNull(source, at(source).resource)
        }
    }

    @Test fun `arbitrary screen and frame receivers need type resolution rather than variable name guesses`() {
        val cases = listOf(
            "with macro.screen.capture() as picture:\n    picture.find('Sta" to "imageTargets",
            "screen = macro.screen\nscreen.template(resource='Sta" to "imageTargets",
            "def observe(picture):\n    picture.find_all(images=['ready', 'Sta" to "imageTargets",
            "picture.read_number(target='Sta" to "numberTargets",
            "picture.read_text('Sta" to "textTargets",
            "get_picture().find_multi('Sta" to "imageTargets",
        )
        for ((source, kind) in cases) {
            val cursor = at(source)
            assertNull(source, cursor.resource)
            assertFalse(cursor.inCode)
            val candidate = checkNotNull(cursor.pendingResource) { source }
            assertEquals(kind, candidate.kind.collection)
            assertEquals("Sta", candidate.prefix)
            val offset = checkNotNull(candidate.definitionOffset)
            assertEquals('(', source[offset + 1])
        }
        for (source in listOf("picture.find_all(['ready'], region=['Sta", "picture.find(['Sta", "picture.find(f'Sta",
                "picture.find('''Sta", "picture.find_all([build_name('Sta", "# picture.find('Sta")) {
            assertNull(source, at(source).pendingResource)
        }
    }

    @Test fun `signature hints follow nested and multiline calls and remain during string arguments`() {
        assertEquals("tap", at("macro.tap(sum([1, 2]), ").call?.name)
        assertEquals("detect_image", at("macro.wait_for(lambda: macro.detect_image(").call?.name)
        assertEquals("wait_for", at("macro.wait_for(lambda: macro.detect_image('ready'), ").call?.name)
        val string = at("macro.detect_image(\"ready")
        assertEquals("detect_image", string.call?.name)
        assertNull(string.prefix)
        assertFalse(string.inCode)
        assertEquals("tap", at("macro.tap(\n    100,\n    ").call?.name)
        assertNull(at("macro.tap(100, 200)").call)
        assertNull(at("'macro.tap('").call)
        assertNull(at("other.macro.tap(").call)
    }

    @Test fun `completion inserts an editable call and preserves existing parentheses and identifier suffixes`() {
        val tap = api.members.single { it.name == "tap" }
        assertEquals(PythonApiCompletionEdit(6, 8, "tap()", 10), tap.completion("macro.ta", 8, 2))
        assertEquals(PythonApiCompletionEdit(6, 9, "tap", 9), tap.completion("macro.tap(100, 200)", 8, 2))
        assertEquals(PythonApiCompletionEdit(6, 8, "tap", 9), tap.completion("macro.ta (100, 200)", 8, 2))
        val cancelled = api.members.single { it.name == "GroupCancelled" }
        assertEquals("GroupCancelled", cancelled.completion("macro.G", 7, 1).text)
        assertTrue(cancelled.documentation.contains("control flow"))
        val failed = api.members.single { it.name == "CapabilityError" }
        assertEquals("CapabilityError", failed.completion("macro.Cap", 9, 3).text)
        assertTrue(failed.documentation.contains("failed Android/screen operation"))
        assertTrue(failed.documentation.contains("Stop"))
    }

    @Test fun `phone and desktop share resource argument fixtures including nested calls and string exclusions`() {
        val fixtures = Json.parseToJsonElement(File(root, "tools/vscode-macrion/test/fixtures/resource-context.json").readText()).jsonArray
        for (item in fixtures) {
            val fixture = item.jsonObject
            val marked = fixture.getValue("source").jsonPrimitive.content
            val offset = marked.indexOf("<cursor>")
            val source = marked.replace("<cursor>", "")
            val resource = api.cursor(source, offset).resource
            if ("kind" !in fixture) assertNull(marked, resource)
            else {
                assertNotNull(marked, resource)
                resource!!
                assertEquals(marked, fixture.getValue("kind").jsonPrimitive.content, resource.kind.collection)
                assertEquals(marked, fixture.getValue("prefix").jsonPrimitive.content, resource.prefix)
                assertEquals(marked, fixture.getValue("replacement").jsonPrimitive.content, source.substring(resource.start, resource.end))
            }
        }
    }

    @Test fun `all API methods carry help and resource matching accepts names or stable keys`() {
        assertTrue(api.members.filter { it.callable }.all { it.documentation.isNotBlank() })
        assertTrue(api.members.single { it.name == "wait_for" }.documentation.contains("seconds"))
        assertTrue(api.members.single { it.name == "setting" }.documentation.contains("latest"))
        val resource = PythonResource("imageTargets", "image_123", "Start battle")
        assertTrue(resource.matches("START"))
        assertTrue(resource.matches("image_"))
        assertFalse(resource.matches("reward"))
        assertNull(at("object . macro . det").prefix)
    }
}
