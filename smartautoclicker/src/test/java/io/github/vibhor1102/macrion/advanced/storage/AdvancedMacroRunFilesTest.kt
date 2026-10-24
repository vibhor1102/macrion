/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.storage

import android.app.Application
import io.github.vibhor1102.macrion.advanced.project.PythonRunProject
import io.github.vibhor1102.macrion.advanced.proof.screenProofWorkerMetadataJson
import java.io.File
import java.nio.file.Files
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
class AdvancedMacroRunFilesTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun draft() = AdvancedMacroDraft("Runtime files", "pass\n")

    @Test fun `macro data survives source saves reopening and separate run snapshots`() {
        val directory = temporary.newFolder("macros")
        val store = AdvancedMacroStore(directory)
        val original = store.create(draft())
        val first = store.prepareRunFiles(original.id, original.revision, 100)
        File(first.dataDirectory, "state.json").writeText("{\"count\":1}")
        File(first.logDirectory, "custom.log").writeText("first run")
        first.finish("stopped", 200)
        val edited = store.save(original.id, original.draft.copy(source = "updated source"), original.revision)
        val second = AdvancedMacroStore(directory).prepareRunFiles(edited.id, edited.revision, 300)
        assertEquals(first.dataDirectory, second.dataDirectory)
        assertNotEquals(first.logDirectory, second.logDirectory)
        assertNotEquals(first.runId, second.runId)
        assertEquals("{\"count\":1}", File(second.dataDirectory, "state.json").readText())
        assertEquals("first run", File(first.logDirectory, "custom.log").readText())
        assertFalse(File(second.logDirectory, "custom.log").exists())
        val old = JSONObject(File(first.logDirectory, "run.json").readText())
        assertEquals(1L, old.getLong("revision"))
        assertEquals("stopped", old.getString("status"))
        assertEquals(200L, old.getLong("finishedAtMs"))
        val next = JSONObject(File(second.logDirectory, "run.json").readText())
        assertEquals(2L, next.getLong("revision"))
        assertEquals("starting", next.getString("status"))
        assertFalse(next.has("finishedAtMs"))
    }

    @Test fun `unrelated macros have independent data directories and run metadata matches the snapshot`() {
        val store = AdvancedMacroStore(temporary.newFolder("macros"))
        val first = store.create(draft())
        val second = store.create(draft())
        val firstFiles = store.prepareRunFiles(first.id, 1)
        val secondFiles = store.prepareRunFiles(second.id, 1)
        assertNotEquals(firstFiles.dataDirectory, secondFiles.dataDirectory)
        File(firstFiles.dataDirectory, "state.txt").writeText("first")
        assertFalse(File(secondFiles.dataDirectory, "state.txt").exists())
        val paths = JSONObject(first.screenProofWorkerMetadataJson(firstFiles)).getJSONObject("runtimeFiles")
        assertEquals(firstFiles.dataDirectory.path, paths.getString("dataDir"))
        assertEquals(firstFiles.logDirectory.path, paths.getString("logDir"))
        assertThrows(IllegalArgumentException::class.java) { second.screenProofWorkerMetadataJson(firstFiles) }
        assertThrows(IllegalArgumentException::class.java) { first.copy(revision = 2).screenProofWorkerMetadataJson(firstFiles) }
    }

    @Test fun `source cleanup retains runtime files and run records finish only once`() {
        val store = AdvancedMacroStore(temporary.newFolder("macros"))
        val document = store.create(draft())
        val files = store.prepareRunFiles(document.id, 1)
        val project = PythonRunProject.create(temporary.newFolder("private"), document.draft.pythonFiles())
        File(files.dataDirectory, "kept.txt").writeText("saved")
        files.finish("completed", 100)
        files.finish("error", 200)
        project.close()
        assertFalse(project.directory.exists())
        assertEquals("saved", File(files.dataDirectory, "kept.txt").readText())
        val metadata = JSONObject(File(files.logDirectory, "run.json").readText())
        assertEquals("completed", metadata.getString("status"))
        assertEquals(100L, metadata.getLong("finishedAtMs"))
    }

    @Test fun `deleted macros cannot recreate data and symlinks cannot redirect runtime directories`() {
        val root = temporary.newFolder("macros")
        val store = AdvancedMacroStore(root)
        val document = store.create(draft())
        val other = temporary.newFolder("outside")
        Files.createSymbolicLink(File(root, "${document.id}/data").toPath(), other.toPath())
        assertThrows(AdvancedMacroStorageException::class.java) { store.prepareRunFiles(document.id, 1) }
        assertTrue(other.listFiles()!!.isEmpty())
        Files.delete(File(root, "${document.id}/data").toPath())
        store.delete(document.id)
        assertThrows(AdvancedMacroStorageException::class.java) { store.prepareRunFiles(document.id, 1) }
        assertFalse(File(root, document.id).exists())
    }
}
