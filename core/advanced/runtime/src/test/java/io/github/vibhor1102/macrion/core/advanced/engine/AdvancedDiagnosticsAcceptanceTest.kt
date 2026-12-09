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
package io.github.vibhor1102.macrion.core.advanced.engine

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Point
import android.os.Build
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedExecutionState
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectLoadResult
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedRunError
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedScript
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedStopReason
import io.github.vibhor1102.macrion.core.advanced.project.AdvancedProjectRepository
import io.github.vibhor1102.macrion.core.advanced.project.AdvancedProjectRunLogWriter
import io.github.vibhor1102.macrion.core.advanced.runtime.AdvancedCapabilityBridge
import io.github.vibhor1102.macrion.core.advanced.runtime.PythonRunOutcome
import io.github.vibhor1102.macrion.core.advanced.runtime.PythonRuntime
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class AdvancedDiagnosticsAcceptanceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `persisted project log and state diagnose entry syntax error module exception and clean stop without host path leaks`() =
        runBlocking {
            val projectsRoot = File(tempFolder.root, "secret_app_root/advanced_projects")
            val logsRoot = File(tempFolder.root, "secret_app_root/advanced_logs")
            val repo = AdvancedProjectRepository(projectsRoot = projectsRoot, logsRoot = logsRoot)
            repo.saveProject(
                id = "diag-proj",
                name = "Diagnostic Demo",
                entryPoint = "flows/main.py",
                files = mapOf(
                    "flows/main.py" to "from helpers import step\nstep.run()\n".toByteArray(),
                    "helpers/step.py" to "def run():\n    raise ValueError('bad step')\n".toByteArray(),
                ),
            )
            val loaded = repo.loadForRun("diag-proj") as AdvancedProjectLoadResult.Success
            assertEquals("flows/main.py", loaded.script.entryPoint)

            val recordedScriptNames = mutableListOf<String>()
            val mode = intArrayOf(0)
            val waitEntered = CountDownLatch(1)
            val releaseWait = CountDownLatch(1)

            val fakeRuntime = object : PythonRuntime {
                override fun runScript(
                    runId: String,
                    scriptName: String,
                    source: String,
                    bridge: AdvancedCapabilityBridge,
                    settingsJson: String?,
                    dataDirPath: String?,
                    logDirPath: String?,
                    projectDirPath: String?,
                    onLog: (String) -> Unit,
                ): PythonRunOutcome {
                    recordedScriptNames += scriptName
                    return when (mode[0]) {
                        0 -> PythonRunOutcome(
                            status = "error",
                            errorType = "SyntaxError",
                            errorMessage = "invalid syntax ($scriptName, line 2)",
                            traceback = "  File \"$scriptName\", line 2\nSyntaxError: invalid syntax",
                            errorFile = scriptName,
                            errorLine = 2,
                            logs = listOf("pre-check"),
                        )
                        1 -> {
                            bridge.setTextJson("""{"text":"TOP_SECRET_INPUT","submit":false}""")
                            PythonRunOutcome(
                                status = "error",
                                errorType = "ValueError",
                                errorMessage = "Missing <data_dir>/config.json",
                                traceback = "Traceback (most recent call last):\n  File \"$scriptName\", line 2, in <module>\n  File \"helpers/step.py\", line 2, in run\nValueError: Missing <data_dir>/config.json",
                                errorFile = "helpers/step.py",
                                errorLine = 2,
                                logs = listOf("starting step"),
                            )
                        }
                        else -> {
                            onLog("waiting on screen")
                            waitEntered.countDown()
                            releaseWait.await(5, TimeUnit.SECONDS)
                            PythonRunOutcome(status = "stopped", reason = "user_stop", logs = listOf("waiting on screen"))
                        }
                    }
                }

                override fun stopScript(runId: String, reason: String, interrupt: Boolean) {
                    releaseWait.countDown()
                }

                override fun isInitialized(): Boolean = true
            }

            val engine = createEngine(fakeRuntime)
            val detector = mockk<ImageDetector>(relaxed = true)

            // 1. Syntax error in entry point
            mode[0] = 0
            assertTrue(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = loaded.script,
                    templateProvider = loaded.templateProvider,
                    imageDetectorFactory = { detector },
                ),
            )
            val syntaxFailed = withTimeout(3_000L) {
                engine.state.first { it is AdvancedExecutionState.Failed }
            } as AdvancedExecutionState.Failed
            withTimeout(3_000L) { while (!engine.isQuiescent()) delay(10L) }
            val syntaxErr = syntaxFailed.error as AdvancedRunError.PythonRuntimeError
            assertEquals("flows/main.py", syntaxErr.file)
            assertEquals(2, syntaxErr.line)
            val statusFile = File(loaded.project.logDir, AdvancedProjectRunLogWriter.STATUS_FILE_NAME)
            val logFile = File(loaded.project.logDir, AdvancedProjectRunLogWriter.LOG_FILE_NAME)
            assertTrue(statusFile.isFile)
            assertTrue(logFile.isFile)
            val syntaxStatus = JSONObject(statusFile.readText())
            assertEquals("failed", syntaxStatus.getString("status"))
            assertEquals("flows/main.py", syntaxStatus.getString("errorFile"))
            assertEquals(2, syntaxStatus.getInt("errorLine"))
            assertTrue(logFile.readText().contains("location: flows/main.py:2"))

            // 2. Runtime exception in another module with sensitive text input
            mode[0] = 1
            assertTrue(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = loaded.script,
                    templateProvider = loaded.templateProvider,
                    imageDetectorFactory = { detector },
                ),
            )
            val modFailed = withTimeout(3_000L) {
                engine.state.first { it is AdvancedExecutionState.Failed }
            } as AdvancedExecutionState.Failed
            withTimeout(3_000L) { while (!engine.isQuiescent()) delay(10L) }
            val modErr = modFailed.error as AdvancedRunError.PythonRuntimeError
            assertEquals("helpers/step.py", modErr.file)
            assertEquals(2, modErr.line)
            val modStatus = JSONObject(statusFile.readText())
            assertEquals("helpers/step.py", modStatus.getString("errorFile"))
            assertEquals(2, modStatus.getInt("errorLine"))
            val modLogText = logFile.readText()
            assertTrue(modLogText.contains("location: helpers/step.py:2"))
            assertFalse(modLogText.contains("secret_app_root"))
            assertFalse(modLogText.contains("TOP_SECRET_INPUT"))
            assertFalse(modStatus.toString().contains("TOP_SECRET_INPUT"))

            // 3. Cancellation while waiting never reports Stop as a failure/crash
            mode[0] = 2
            assertTrue(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = loaded.script,
                    templateProvider = loaded.templateProvider,
                    imageDetectorFactory = { detector },
                ),
            )
            assertTrue(waitEntered.await(3, TimeUnit.SECONDS))
            assertTrue(engine.stopAndAwait(AdvancedStopReason.USER_STOP, timeoutMs = 3_000L))
            val stopped = engine.state.value as AdvancedExecutionState.Stopped
            assertEquals(AdvancedStopReason.USER_STOP, stopped.reason)
            val stopStatus = JSONObject(statusFile.readText())
            assertEquals("stopped", stopStatus.getString("status"))
            assertEquals("user_stop", stopStatus.getString("stopReason"))
            assertFalse(stopStatus.has("errorType"))
            assertFalse(stopStatus.has("errorFile"))
            val stopLogText = logFile.readText()
            assertTrue(stopLogText.contains("status: stopped"))
            assertTrue(stopLogText.contains("stop_reason: user_stop"))
            assertFalse(stopLogText.contains("--- traceback ---"))
            assertEquals(listOf("flows/main.py", "flows/main.py", "flows/main.py"), recordedScriptNames)
        }

    @Test
    fun `log persistence failure does not obscure original error or strand subsequent relaunch`() =
        runBlocking {
            val badLogDir = tempFolder.newFolder("blocked_logs")
            // Replace target log file with a directory so AdvancedProjectRunLogWriter hits IOException.
            assertTrue(File(badLogDir, AdvancedProjectRunLogWriter.LOG_FILE_NAME).mkdirs())
            val healthyLogDir = tempFolder.newFolder("healthy_logs")

            val outcomes = ArrayDeque(
                listOf(
                    PythonRunOutcome(
                        status = "error",
                        errorType = "ValueError",
                        errorMessage = "original script error",
                        errorFile = "main.py",
                        errorLine = 4,
                    ),
                    PythonRunOutcome(status = "completed", logs = listOf("second run ok")),
                ),
            )
            val runtime = object : PythonRuntime {
                override fun runScript(
                    runId: String,
                    scriptName: String,
                    source: String,
                    bridge: AdvancedCapabilityBridge,
                    settingsJson: String?,
                    dataDirPath: String?,
                    logDirPath: String?,
                    projectDirPath: String?,
                    onLog: (String) -> Unit,
                ): PythonRunOutcome = outcomes.removeFirst()

                override fun stopScript(runId: String, reason: String, interrupt: Boolean) = Unit
                override fun isInitialized(): Boolean = true
            }

            val engine = createEngine(runtime)
            val detector = mockk<ImageDetector>(relaxed = true)

            assertTrue(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = AdvancedScript(
                        id = "io-fail",
                        name = "io_fail",
                        entryPoint = "main.py",
                        source = "pass",
                        logDir = badLogDir,
                    ),
                    templateProvider = { null },
                    imageDetectorFactory = { detector },
                ),
            )
            val failed = withTimeout(3_000L) {
                engine.state.first { it is AdvancedExecutionState.Failed }
            } as AdvancedExecutionState.Failed
            withTimeout(3_000L) { while (!engine.isQuiescent()) delay(10L) }
            val err = failed.error as AdvancedRunError.PythonRuntimeError
            assertEquals("ValueError", err.errorType)
            assertEquals("original script error", err.message)
            assertEquals("main.py", err.file)
            assertEquals(4, err.line)
            assertTrue(engine.isQuiescent())

            // Relaunch succeeds cleanly and does not mix prior failure state into healthy logs.
            assertTrue(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = AdvancedScript(
                        id = "io-fail",
                        name = "io_fail",
                        entryPoint = "main.py",
                        source = "pass",
                        logDir = healthyLogDir,
                    ),
                    templateProvider = { null },
                    imageDetectorFactory = { detector },
                ),
            )
            val completed = withTimeout(3_000L) {
                engine.state.first { it is AdvancedExecutionState.Completed }
            } as AdvancedExecutionState.Completed
            withTimeout(3_000L) { while (!engine.isQuiescent()) delay(10L) }
            assertEquals(listOf("second run ok"), completed.logs)
            val statusJson = JSONObject(File(healthyLogDir, AdvancedProjectRunLogWriter.STATUS_FILE_NAME).readText())
            assertEquals("completed", statusJson.getString("status"))
            assertFalse(statusJson.has("errorType"))
        }

    private fun createEngine(pythonRuntime: PythonRuntime): AdvancedEngine {
        val displayConfigManager = mockk<DisplayConfigManager>(relaxed = true).apply {
            every { displayConfig } returns DisplayConfig(Point(1080, 1920), 0, 0, emptyMap())
            every { isDisplayRotationCurrent() } returns true
        }
        val displayRecorder = mockk<DisplayRecorder>(relaxed = true).apply {
            coEvery { startProjection(any(), any(), any(), any(), any()) } returns Unit
            coEvery { startScreenRecord(any()) } returns true
            coEvery { validateScreenCapture() } returns true
            coEvery { stopScreenRecord() } returns Unit
            every { isCaptureGeometryReady() } returns true
            every { isCaptureAreaIncompatible() } returns false
            coEvery { acquireLatestBitmap() } returns Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888)
        }
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true).apply {
            every { writeTextOnFocusedItem(any(), any()) } returns true
        }
        return AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            displayConfigManager = displayConfigManager,
            displayRecorder = displayRecorder,
            actionExecutor = actionExecutor,
            pythonRuntime = pythonRuntime,
        )
    }
}
