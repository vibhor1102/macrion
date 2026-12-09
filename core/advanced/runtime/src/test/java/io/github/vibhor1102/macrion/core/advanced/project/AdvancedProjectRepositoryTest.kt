/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.advanced.project

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedExecutionState
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectLoadResult
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectRunStatus
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedRunError
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedStopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class AdvancedProjectRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createRepo(clock: () -> Long = System::currentTimeMillis): AdvancedProjectRepository {
        val filesRoot = File(tempFolder.root, "files/advanced_projects")
        val logsRoot = File(tempFolder.root, "noBackup/advanced_logs")
        return AdvancedProjectRepository(filesRoot, logsRoot, clockMs = clock)
    }

    private fun pngBytes(width: Int = 24, height: Int = 24, color: Int = Color.RED): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            eraseColor(color)
        }
        return ByteArrayOutputStream().use { out ->
            assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
            out.toByteArray()
        }
    }

    @Test
    fun `save list loadForRun and project-relative template resolution work end-to-end without auto-execution`() {
        var now = 1_000L
        val repo = createRepo { now += 10L; now }

        val saved = repo.saveProject(
            id = "farm_bot-1",
            name = "Farm Bot",
            entryPoint = "bot/entry.py",
            files = mapOf(
                "bot/entry.py" to "import helpers\nraise RuntimeError('must not execute on load')".toByteArray(),
                "helpers.py" to "VALUE = 42".toByteArray(),
                "templates/confirm.png" to pngBytes(30, 20, Color.GREEN),
            ),
            settingsJson = """{"threshold": 0.9}""",
        )

        assertEquals("farm_bot-1", saved.id)
        assertEquals("Farm Bot", saved.name)
        assertEquals("bot/entry.py", saved.entryPoint)
        assertEquals("""{"threshold":0.9}""", saved.settingsJson)

        val list = repo.listProjects()
        assertEquals(1, list.size)
        assertEquals("farm_bot-1", list.single().id)

        // Loading for run validates & reads without ever executing Python.
        val loaded = repo.loadForRun("farm_bot-1") as AdvancedProjectLoadResult.Success
        assertEquals("farm_bot-1", loaded.script.id)
        assertTrue(loaded.script.source.contains("import helpers"))
        assertEquals(saved.projectDir, loaded.script.projectDir)
        assertEquals(saved.dataDir, loaded.script.dataDir)
        assertEquals(saved.logDir, loaded.script.logDir)

        // Exact relative path, implicit extension, and templates/ shorthand all resolve cleanly.
        val byExact = loaded.templateProvider.loadTemplate("templates/confirm.png")
        val byNoExt = loaded.templateProvider.loadTemplate("templates/confirm")
        val byShorthand = loaded.templateProvider.loadTemplate("confirm")
        assertNotNull(byExact)
        assertNotNull(byNoExt)
        assertNotNull(byShorthand)
        assertEquals(30, byExact!!.width)
        assertEquals(20, byExact.height)

        // Preserves dataDir/logDir across successive project file updates and cleans up on delete.
        File(saved.dataDir, "state.txt").writeText("run-1")
        File(saved.logDir, "run.log").writeText("line-1\n")

        val updated = repo.saveProject(
            id = "farm_bot-1",
            name = "Farm Bot v2",
            entryPoint = "main.py",
            files = mapOf("main.py" to "print('v2')".toByteArray()),
            replaceExistingFiles = true,
        )
        assertEquals("run-1", File(updated.dataDir, "state.txt").readText())
        assertTrue(File(updated.logDir, "run.log").isFile)
        assertFalse(File(updated.projectDir, "helpers.py").exists())

        assertTrue(repo.deleteProject("farm_bot-1"))
        assertTrue(repo.listProjects().isEmpty())
        assertTrue(repo.loadForRun("farm_bot-1") is AdvancedProjectLoadResult.NotFound)
    }

    @Test
    fun `malformed ids out-of-project paths symlinks and bad descriptors are rejected cleanly`() {
        val repo = createRepo()

        // Invalid project IDs
        for (badId in listOf("", " ", "../evil", "a/b", "a..b", ".hidden")) {
            var threw = false
            try {
                repo.saveProject(
                    id = badId,
                    name = "Bad",
                    files = mapOf("main.py" to "pass".toByteArray()),
                )
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected bad id '$badId' to fail", threw)
            assertTrue(repo.loadForRun(badId) is AdvancedProjectLoadResult.Invalid)
        }

        // Escaping entryPoint or file paths
        for (badPath in listOf("../escape.py", "/etc/passwd.py", "bot\\entry.py", "file://evil.py", "a\u0000b.py", "readme.txt")) {
            var threw = false
            try {
                repo.saveProject(
                    id = "safe_id",
                    name = "Safe",
                    entryPoint = badPath,
                    files = mapOf("main.py" to "pass".toByteArray()),
                )
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected bad entryPoint '$badPath' to fail", threw)
        }

        val saved = repo.saveProject(
            id = "safe_project",
            name = "Safe",
            entryPoint = "main.py",
            files = mapOf(
                "main.py" to "pass".toByteArray(),
                "templates/ok.png" to pngBytes(),
            ),
        )

        // Malformed or escaping template paths must be rejected and return null cleanly.
        val outsidePng = File(tempFolder.root, "outside.png").apply { writeBytes(pngBytes()) }
        val symlinkTemplate = File(saved.projectDir, "templates/escape.png")
        Files.createSymbolicLink(symlinkTemplate.toPath(), outsidePng.toPath())

        val provider = ProjectTemplateProvider(saved.projectDir)
        for (badTemplate in listOf("", "  ", "../project.json", "../settings.json", "/sdcard/x.png", "templates\\ok.png", "ok\u0000.png", "templates/escape.png")) {
            assertNull("Expected '$badTemplate' to be rejected", provider.loadTemplate(badTemplate))
        }

        // Corrupt descriptor returns Invalid instead of crashing.
        File(saved.projectDir.parentFile, "project.json").writeText("{not-json")
        assertTrue(repo.loadForRun("safe_project") is AdvancedProjectLoadResult.Invalid)
    }

    @Test
    fun `failed replacement preserves previous project and delete unlinks directory symlinks safely`() {
        val repo = createRepo()

        // Save initial valid version of target project and a separate neighbor project.
        repo.saveProject(
            id = "primary_proj",
            name = "Primary v1",
            entryPoint = "main.py",
            files = mapOf("main.py" to "print('v1')".toByteArray()),
            settingsJson = """{"ver": 1}""",
        )
        val neighbor = repo.saveProject(
            id = "neighbor_proj",
            name = "Neighbor",
            entryPoint = "main.py",
            files = mapOf("main.py" to "print('neighbor')".toByteArray()),
        )

        // Replacement with conflicting file/directory path must fail without clobbering v1.
        var threwConflict = false
        try {
            repo.saveProject(
                id = "primary_proj",
                name = "Primary Broken",
                entryPoint = "main.py",
                files = mapOf(
                    "main.py" to "print('broken')".toByteArray(),
                    "sub" to "not-a-dir".toByteArray(),
                    "sub/child.py" to "print('nested')".toByteArray(),
                ),
                replaceExistingFiles = true,
            )
        } catch (_: IllegalArgumentException) {
            threwConflict = true
        }
        assertTrue(threwConflict)

        val stillValid = repo.loadForRun("primary_proj") as AdvancedProjectLoadResult.Success
        assertEquals("Primary v1", stillValid.script.name)
        assertEquals("print('v1')", stillValid.script.source)
        assertEquals("""{"ver":1}""", stillValid.script.settingsJson)

        // Deleting a project that contains a symlink to another project directory must NOT delete neighbor files.
        val symlinkToNeighbor = File(stillValid.project.projectDir, "linked_neighbor")
        Files.createSymbolicLink(symlinkToNeighbor.toPath(), neighbor.projectDir.toPath())

        assertTrue(repo.deleteProject("primary_proj"))
        assertTrue(repo.loadForRun("primary_proj") is AdvancedProjectLoadResult.NotFound)

        val neighborLoaded = repo.loadForRun("neighbor_proj") as AdvancedProjectLoadResult.Success
        assertEquals("print('neighbor')", neighborLoaded.script.source)
    }

    @Test
    fun `nextAvailableProjectId generates non-colliding IDs from archive names`() {
        val repo = createRepo()

        val firstId = repo.nextAvailableProjectId("My Bot (v1).zip")
        assertEquals("My-Bot-v1", firstId)

        repo.saveProject(
            id = firstId,
            name = "My Bot",
            files = mapOf("main.py" to "print('first')".toByteArray()),
        )

        val secondId = repo.nextAvailableProjectId("My Bot (v1).zip")
        assertEquals("My-Bot-v1-2", secondId)
        assertEquals("project", repo.nextAvailableProjectId("..zip"))
    }

    @Test
    fun `trust acknowledgement persists in app-private projects root without listing as project`() {
        val repo = createRepo()

        assertFalse(repo.hasAcknowledgedTrust())
        repo.acknowledgeTrust()
        assertTrue(repo.hasAcknowledgedTrust())
        assertTrue(repo.listProjects().isEmpty())
    }

    @Test
    fun `getLastRunSummary distinguishes completed, stopped, and failed runs with file and line`() {
        val repo = createRepo()
        val project = repo.saveProject(
            id = "summary_proj",
            name = "Summary",
            entryPoint = "flows/entry.py",
            files = mapOf("flows/entry.py" to "print('ok')".toByteArray()),
        )
        assertNull(repo.getLastRunSummary(project.id))

        val loaded = repo.loadForRun(project.id) as AdvancedProjectLoadResult.Success

        AdvancedProjectRunLogWriter.write(
            loaded.script,
            AdvancedExecutionState.Stopped(
                runId = "run-stop",
                scriptId = project.id,
                scriptName = project.name,
                reason = AdvancedStopReason.USER_STOP,
                durationMs = 42L,
                logs = listOf("stopped cleanly"),
            ),
        )
        val stopped = repo.getLastRunSummary(project.id)
        assertNotNull(stopped)
        assertEquals(AdvancedProjectRunStatus.STOPPED, stopped?.status)
        assertEquals("user_stop", stopped?.stopReason)
        assertEquals("run-stop", stopped?.runId)

        AdvancedProjectRunLogWriter.write(
            loaded.script,
            AdvancedExecutionState.Failed(
                runId = "run-fail",
                scriptId = project.id,
                scriptName = project.name,
                error = AdvancedRunError.PythonRuntimeError(
                    errorType = "ValueError",
                    message = "bad threshold",
                    file = "helpers/broken.py",
                    line = 12,
                ),
                durationMs = 15L,
                logs = emptyList(),
            ),
        )
        val failed = repo.getLastRunSummary(project.id)
        assertNotNull(failed)
        assertEquals(AdvancedProjectRunStatus.FAILED, failed?.status)
        assertEquals("ValueError", failed?.errorType)
        assertEquals("helpers/broken.py", failed?.errorFile)
        assertEquals(12, failed?.errorLine)
        assertTrue(failed?.logText?.contains("helpers/broken.py:12") == true)
    }
}
