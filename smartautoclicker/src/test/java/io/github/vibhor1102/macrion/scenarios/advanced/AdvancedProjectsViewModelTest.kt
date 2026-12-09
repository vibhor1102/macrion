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
package io.github.vibhor1102.macrion.scenarios.advanced

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.os.Build
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedExecutionState
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectLoadResult
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectRunStatus
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedRunError
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedStopReason
import io.github.vibhor1102.macrion.core.advanced.project.AdvancedProjectImporter
import io.github.vibhor1102.macrion.core.advanced.project.AdvancedProjectRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE], application = Application::class)
class AdvancedProjectsViewModelTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `importZip avoids destructive overwrite and never executes or acknowledges trust`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val projectsRoot = File(tempFolder.root, "projects")
            val logsRoot = File(tempFolder.root, "logs")
            val cacheDir = File(tempFolder.root, "cache").apply { mkdirs() }
            val repository = AdvancedProjectRepository(projectsRoot, logsRoot)

            val firstZip = buildZipBytes(
                "macrion-project.json" to """{"name":"First Bot","entryPoint":"main.py"}""".toByteArray(),
                "main.py" to "print('first')".toByteArray(),
            )
            val secondZip = buildZipBytes(
                "macrion-project.json" to """{"name":"Second Bot","entryPoint":"main.py"}""".toByteArray(),
                "main.py" to "print('second')".toByteArray(),
            )
            val uri1 = Uri.parse("content://qa/first.zip")
            val uri2 = Uri.parse("content://qa/second.zip")
            val resolver = mockk<ContentResolver> {
                every { openInputStream(uri1) } answers { ByteArrayInputStream(firstZip) }
                every { openInputStream(uri2) } answers { ByteArrayInputStream(secondZip) }
            }
            val importer = AdvancedProjectImporter(
                repository = repository,
                tempDir = cacheDir,
                contentResolverProvider = { resolver },
                ioDispatcher = dispatcher,
            )
            val engineState = MutableStateFlow<AdvancedExecutionState>(AdvancedExecutionState.Idle)
            val vm = AdvancedProjectsViewModel(
                repository = repository,
                importer = importer,
                engineState = engineState,
                displayNameResolver = { "shared-name.zip" },
                ioDispatcher = dispatcher,
            )
            runCurrent()

            vm.importZip(uri1)
            runCurrent()
            vm.importZip(uri2)
            runCurrent()

            val state = vm.uiState.value
            assertEquals(2, state.projects.size)
            assertEquals(setOf("shared-name", "shared-name-2"), state.projects.map { it.id }.toSet())
            assertFalse(repository.hasAcknowledgedTrust())
            assertTrue(state.projects.all { it.lastRunSummary == null })
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `first run requires trust confirmation and terminal engine states refresh stop vs failure details`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val projectsRoot = File(tempFolder.root, "projects")
            val logsRoot = File(tempFolder.root, "logs")
            val cacheDir = File(tempFolder.root, "cache").apply { mkdirs() }
            val repository = AdvancedProjectRepository(projectsRoot, logsRoot)
            val project = repository.saveProject(
                id = "alpha",
                name = "Alpha",
                entryPoint = "flows/entry.py",
                files = mapOf("flows/entry.py" to "print('alpha')".toByteArray()),
            )
            val loaded = repository.loadForRun(project.id) as AdvancedProjectLoadResult.Success
            val importer = AdvancedProjectImporter(
                repository = repository,
                tempDir = cacheDir,
                contentResolverProvider = { null },
                ioDispatcher = dispatcher,
            )
            val engineState = MutableStateFlow<AdvancedExecutionState>(AdvancedExecutionState.Idle)
            val vm = AdvancedProjectsViewModel(
                repository = repository,
                importer = importer,
                engineState = engineState,
                displayNameResolver = { null },
                ioDispatcher = dispatcher,
            )
            runCurrent()

            val launched = ArrayList<String>()
            vm.requestRun(project.id) { launched += it }
            runCurrent()
            assertTrue(launched.isEmpty())
            assertEquals(project.id, vm.uiState.value.pendingTrustRunProjectId)

            vm.dismissTrustDialog()
            assertNull(vm.uiState.value.pendingTrustRunProjectId)
            assertFalse(repository.hasAcknowledgedTrust())

            vm.requestRun(project.id) { launched += it }
            runCurrent()
            vm.confirmTrustAndRun { launched += it }
            runCurrent()
            assertEquals(listOf(project.id), launched)
            assertTrue(repository.hasAcknowledgedTrust())

            // Running state is exposed while active and prevents duplicate trust prompts once acknowledged.
            engineState.value = AdvancedExecutionState.Running("run-1", project.id, project.name, 100L)
            runCurrent()
            assertEquals(AdvancedRunPhase.RUNNING, vm.uiState.value.runPhase)

            // Subsequent run triggers launch immediately without re-prompting trust once idle.
            writeRunOutcome(
                logDir = project.logDir,
                statusJson = """{"runId":"run-1","status":"stopped","stopReason":"user_stop","durationMs":120,"logLineCount":0}""",
                logText = "Status: stopped (user_stop)\n",
            )
            engineState.value = AdvancedExecutionState.Stopped("run-1", project.id, project.name, AdvancedStopReason.USER_STOP, 120L, emptyList())
            runCurrent()
            assertEquals(AdvancedRunPhase.IDLE, vm.uiState.value.runPhase)
            assertEquals(AdvancedProjectRunStatus.STOPPED, vm.uiState.value.projects.single().lastRunSummary?.status)

            vm.requestRun(project.id) { launched += it }
            runCurrent()
            assertEquals(listOf(project.id, project.id), launched)

            // Failed run surfaces relative file & line cleanly.
            val err = AdvancedRunError.PythonRuntimeError(
                errorType = "SyntaxError",
                message = "invalid syntax",
                line = 4,
                file = "flows/entry.py",
            )
            writeRunOutcome(
                logDir = project.logDir,
                statusJson = """{"runId":"run-2","status":"failed","durationMs":25,"errorType":"SyntaxError","errorMessage":"invalid syntax","errorFile":"flows/entry.py","errorLine":4,"logLineCount":0}""",
                logText = "SyntaxError in flows/entry.py:4: invalid syntax\n",
            )
            engineState.value = AdvancedExecutionState.Failed("run-2", project.id, project.name, err, 25L, emptyList())
            runCurrent()
            val summary = vm.uiState.value.projects.single().lastRunSummary!!
            assertEquals(AdvancedProjectRunStatus.FAILED, summary.status)
            assertEquals("flows/entry.py", summary.errorFile)
            assertEquals(4, summary.errorLine)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun writeRunOutcome(logDir: File, statusJson: String, logText: String) {
        logDir.mkdirs()
        File(logDir, "last-run-status.json").writeText(statusJson)
        File(logDir, "last-run.log").writeText(logText)
    }

    private fun buildZipBytes(vararg entries: Pair<String, ByteArray>): ByteArray =
        ByteArrayOutputStream().use { out ->
            ZipOutputStream(out).use { zip ->
                for ((name, bytes) in entries) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
            out.toByteArray()
        }
}
