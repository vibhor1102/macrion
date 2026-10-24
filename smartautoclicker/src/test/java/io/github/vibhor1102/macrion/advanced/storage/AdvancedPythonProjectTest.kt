/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.storage

import android.app.Application
import io.github.vibhor1102.macrion.advanced.project.PythonProjectSources
import io.github.vibhor1102.macrion.advanced.project.PythonRunProject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedPythonProjectTest {
    @get:Rule val temporary = TemporaryFolder()
    private val modules = mapOf("army.py" to "# café 🍃\r\ndef unfinished(\n",
        "recovery/__init__.py" to "from .logic import recover\n", "recovery/logic.py" to "def recover():\n    macro.report('recover')\n")
    private fun draft() = AdvancedMacroDraft("Project", "import army\n", modules = modules)

    @Test fun `files survive saving reopening and independent copies without source normalization`() {
        val root = temporary.newFolder("store")
        val store = AdvancedMacroStore(root)
        val input = modules.toMutableMap()
        val original = store.create(draft().copy(modules = input))
        val snapshot = store.snapshot(original.id)
        input["army.py"] = "changed outside store"
        assertEquals(modules, AdvancedMacroStore(root).load(original.id).draft.modules)
        val copy = store.duplicate(original.id, "Copy")
        store.save(original.id, original.draft.copy(modules = mapOf("new.py" to "pass\n")), 1)
        assertEquals(modules, snapshot.draft.modules)
        assertEquals(modules, store.load(copy.id).draft.modules)
        assertEquals(mapOf("new.py" to "pass\n"), store.load(original.id).draft.modules)
        assertFalse(File(root, "${original.id}/revision-2/army.py").exists())
        assertEquals(modules.getValue("army.py"), File(root, "${copy.id}/revision-1/army.py").readText())
    }

    @Test fun `multi-file portable packages preserve files and use the new package version`() {
        val store = AdvancedMacroStore(temporary.newFolder("store"))
        val original = store.create(draft())
        val output = ByteArrayOutputStream()
        store.exportPackage(original.id, output)
        val entries = unzip(output.toByteArray())
        assertEquals(setOf("manifest.json", "program.py") + modules.keys, entries.keys)
        assertEquals(2, JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8)).getInt("packageVersion"))
        val imported = store.importPackage(ByteArrayInputStream(output.toByteArray()))
        assertNotEquals(original.id, imported.id)
        assertEquals(original.draft.source, imported.draft.source)
        assertEquals(modules, imported.draft.modules)
        assertEquals(1L, imported.revision)
    }

    @Test fun `package rejects missing unlisted duplicate and unsafe module paths before publication`() {
        val store = AdvancedMacroStore(temporary.newFolder("store"))
        val original = store.create(draft())
        val output = ByteArrayOutputStream().also { store.exportPackage(original.id, it) }
        val entries = unzip(output.toByteArray())
        val invalid = listOf(
            entries - "army.py",
            entries + ("unlisted.py" to "pass\n".toByteArray()),
            entries + ("../outside.py" to "pass\n".toByteArray()),
            entries + ("manifest.json" to JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
                .put("modules", JSONArray(listOf("army.py", "army.py"))).toString().toByteArray()),
            entries + ("manifest.json" to JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
                .put("modules", JSONArray(listOf("program.py"))).toString().toByteArray()),
        )
        invalid.forEach { content ->
            assertThrows(AdvancedMacroStorageException::class.java) { store.importPackage(ByteArrayInputStream(zip(content))) }
        }
        assertEquals(1, store.list().size)
        assertEquals(modules, store.load(original.id).draft.modules)
    }

    @Test fun `file validation rejects traversal collisions reserved names and source budgets`() {
        val bad = listOf("../outside.py", "/absolute.py", "army\\helpers.py", "army//helpers.py", "army/./helpers.py",
            "army/bad-name.py", "army.pyc", "macrion.py", "macrion_runtime.py", "__pycache__/army.py")
        bad.forEach { path ->
            assertThrows(path, IllegalArgumentException::class.java) {
                PythonProjectSources.validate(mapOf("program.py" to "pass\n", path to "pass\n"))
            }
        }
        for (files in listOf(mapOf("program.py" to "", "Program.py" to ""),
                mapOf("program.py" to "", "army.py" to "", "army/helpers.py" to ""),
                mapOf("program.py" to "x".repeat(PythonProjectSources.MAX_FILE_BYTES + 1)),
                mapOf("program.py" to "") + (0..4).associate { "file_$it.py" to "x".repeat(PythonProjectSources.MAX_FILE_BYTES) },
                mapOf("program.py" to "") + (0 until PythonProjectSources.MAX_FILES).associate { "file_$it.py" to "" })) {
            assertThrows(IllegalArgumentException::class.java) { PythonProjectSources.validate(files) }
        }
    }

    @Test fun `run files are independent from both the saved revision and later mutable input edits`() {
        val cache = temporary.newFolder("cache")
        val files = draft().pythonFiles().toMutableMap()
        val run = PythonRunProject.create(cache, files)
        try {
            files["army.py"] = "changed"
            assertEquals(modules.getValue("army.py"), File(run.directory, "army.py").readText())
            assertEquals(run.directory, PythonRunProject.resolve(cache, run.directory.path))
            assertThrows(IllegalArgumentException::class.java) { PythonRunProject.resolve(cache, temporary.root.path) }
        } finally { run.close() }
        assertFalse(run.directory.exists())
        run.close()
    }

    @Test fun `desktop wire roundtrip retains all modules and rejects clients dropping them`() {
        val document = AdvancedMacroDocument("project", 1, draft(), emptyMap())
        val wire = AdvancedDesktopDocument.encode(document)
        assertEquals(modules, AdvancedDesktopDocument.decode(wire).modules)
        wire.remove("modules")
        assertThrows(IllegalArgumentException::class.java) { AdvancedDesktopDocument.decode(wire) }
    }

    @Test fun `invalid module edits do not replace the published revision`() {
        val store = AdvancedMacroStore(temporary.newFolder("store"))
        val saved = store.create(draft())
        assertThrows(AdvancedMacroStorageException::class.java) {
            store.save(saved.id, saved.draft.copy(modules = mapOf("program.py" to "other entry")), 1)
        }
        assertEquals(saved.revision, store.load(saved.id).revision)
        assertEquals(modules, store.load(saved.id).draft.modules)
    }

    @Test fun `single-file legacy packages still import without introducing helpers`() {
        val store = AdvancedMacroStore(temporary.newFolder("store"))
        val original = store.create(draft().copy(modules = emptyMap()))
        val output = ByteArrayOutputStream().also { store.exportPackage(original.id, it) }
        val entries = unzip(output.toByteArray())
        entries["manifest.json"] = JSONObject(entries.getValue("manifest.json").toString(Charsets.UTF_8))
            .put("packageVersion", 1).toString().toByteArray()
        val imported = store.importPackage(ByteArrayInputStream(zip(entries)))
        assertEquals(original.draft.source, imported.draft.source)
        assertTrue(imported.draft.modules.isEmpty())
    }

    private fun unzip(bytes: ByteArray) = linkedMapOf<String, ByteArray>().also { result ->
        ZipInputStream(ByteArrayInputStream(bytes)).use { input ->
            while (true) { val entry = input.nextEntry ?: break; result[entry.name] = input.readBytes(); input.closeEntry() }
        }
    }

    private fun zip(entries: Map<String, ByteArray>) = ByteArrayOutputStream().also { output ->
        ZipOutputStream(output).use { zip ->
            entries.forEach { (name, bytes) -> zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
        }
    }.toByteArray()
}
