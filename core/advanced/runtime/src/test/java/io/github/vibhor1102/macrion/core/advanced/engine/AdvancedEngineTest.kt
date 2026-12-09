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

import android.accessibilityservice.GestureDescription
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedExecutionState
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedRunError
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedScript
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedStopReason
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedTemplateProvider
import io.github.vibhor1102.macrion.core.advanced.runtime.AdvancedCapabilityBridge
import io.github.vibhor1102.macrion.core.advanced.runtime.PythonRunOutcome
import io.github.vibhor1102.macrion.core.advanced.runtime.PythonRuntime
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.NumberFormatType
import io.github.vibhor1102.macrion.core.detection.OcrCandidateBox
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.OCRModelsRepository
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class AdvancedEngineTest {

    private fun createDisplayConfigManager(width: Int = 1080, height: Int = 2400): DisplayConfigManager =
        mockk(relaxed = true) {
            every { displayConfig } returns DisplayConfig(
                sizePx = Point(width, height),
                orientation = 1,
                safeInsetTopPx = 0,
                roundedCorners = emptyMap(),
            )
            every { isDisplayRotationCurrent() } returns true
        }

    private fun createDisplayRecorder(
        screenBitmap: Bitmap = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888),
        stoppedCallbackSlot: ((() -> Unit) -> Unit)? = null,
        startRecordSuccess: Boolean = true,
        validateSuccess: Boolean = true,
    ): DisplayRecorder {
        val recorder = mockk<DisplayRecorder>(relaxed = true)
        val listenerSlot = slot<() -> Unit>()
        coEvery {
            recorder.startProjection(
                resultCode = any(),
                data = any(),
                stoppedListener = capture(listenerSlot),
                onContentResize = any(),
                onContentVisibleAgain = any(),
            )
        } answers {
            stoppedCallbackSlot?.invoke(listenerSlot.captured)
        }
        coEvery { recorder.startScreenRecord(any()) } returns startRecordSuccess
        coEvery { recorder.validateScreenCapture() } returns validateSuccess
        every { recorder.isCaptureGeometryReady() } returns true
        every { recorder.isCaptureAreaIncompatible() } returns false
        coEvery { recorder.takeScreenshot() } answers {
            Bitmap.createBitmap(screenBitmap.width, screenBitmap.height, Bitmap.Config.ARGB_8888)
        }
        coEvery { recorder.acquireLatestBitmap() } returns screenBitmap
        return recorder
    }

    private fun createImageDetector(
        found: Boolean = true,
        centerX: Int = 500,
        centerY: Int = 1050,
    ): ImageDetector = mockk(relaxed = true) {
        every {
            detectImage(any(), any(), any(), any(), any())
        } returns if (found) {
            DetectionResult(
                isDetected = true,
                confidenceRate = 0.95,
                position = Point(centerX, centerY),
                size = Point(120, 60),
            )
        } else {
            DetectionResult(isDetected = false)
        }
    }

    @Test
    fun `intentional start runs capture match tap and releases resources on completion`() = runBlocking {
        val displayConfigManager = createDisplayConfigManager()
        val displayRecorder = createDisplayRecorder()
        val detector = createImageDetector(found = true, centerX = 500, centerY = 1050)
        val dispatchedGestures = mutableListOf<GestureDescription>()
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
        coEvery { actionExecutor.dispatchGesture(any(), any()) } coAnswers {
            val gesture = firstArg<GestureDescription>()
            val canDispatch = secondArg<suspend () -> Boolean>()
            assertTrue(canDispatch())
            dispatchedGestures.add(gesture)
            true
        }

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
                val frameEnvelope = JSONObject(bridge.captureFrameJson())
                assertTrue(frameEnvelope.getBoolean("ok"))
                val frameId = frameEnvelope.getJSONObject("data").getString("frameId")

                val matchEnvelope = JSONObject(
                    bridge.findImageJson(
                        JSONObject().put("template", "target_button").put("frameId", frameId).toString(),
                    ),
                )
                val match = matchEnvelope.getJSONObject("data")
                assertTrue(match.getBoolean("found"))
                assertEquals(500, match.getInt("clickX"))
                assertEquals(1050, match.getInt("clickY"))

                val tapEnvelope = JSONObject(
                    bridge.tapJson(
                        JSONObject()
                            .put("x", match.getInt("clickX"))
                            .put("y", match.getInt("clickY"))
                            .put("durationMs", 50)
                            .toString(),
                    ),
                )
                assertTrue(tapEnvelope.getJSONObject("data").getBoolean("completed"))
                assertTrue(bridge.releaseFrame(frameId))
                onLog("Tapped target")
                return PythonRunOutcome(status = "completed", logs = listOf("Tapped target"))
            }

            override fun stopScript(runId: String, reason: String, interrupt: Boolean) = Unit
            override fun isInitialized(): Boolean = true
        }

        val engine = AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            displayConfigManager = displayConfigManager,
            displayRecorder = displayRecorder,
            actionExecutor = actionExecutor,
            pythonRuntime = fakeRuntime,
        )
        val templateBitmap = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
        val endedLatch = CountDownLatch(1)

        assertTrue(
            engine.start(
                resultCode = Activity.RESULT_OK,
                data = Intent(),
                script = AdvancedScript(id = "s1", name = "capture_match_tap", source = "print('ok')"),
                templateProvider = AdvancedTemplateProvider { name ->
                    if (name == "target_button") templateBitmap else null
                },
                imageDetectorFactory = { detector },
                onSessionEnded = { endedLatch.countDown() },
            ),
        )

        val terminal = withTimeout(5_000L) {
            engine.state.first { it is AdvancedExecutionState.Completed }
        } as AdvancedExecutionState.Completed
        assertTrue(endedLatch.await(2, TimeUnit.SECONDS))
        assertEquals(listOf("Tapped target"), terminal.logs)
        assertEquals(1, dispatchedGestures.size)
        assertEquals(1, engine.getLastMetrics()?.peakRetainedFrames)
        assertEquals(1L, engine.getLastMetrics()?.totalCaptures)
        verify(exactly = 1) { detector.init() }
        verify(exactly = 1) { detector.close() }
        coVerify(exactly = 1) { displayRecorder.stopProjection() }
        assertTrue(engine.isIdle())
    }

    @Test
    fun `explicit stop prevents gesture dispatch and transitions cleanly`() = runBlocking {
        val displayConfigManager = createDisplayConfigManager()
        val displayRecorder = createDisplayRecorder()
        val detector = createImageDetector()
        val gestureDispatched = AtomicBoolean(false)
        val gestureEntered = CountDownLatch(1)
        val releaseGesture = CountDownLatch(1)
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
        coEvery { actionExecutor.dispatchGesture(any(), any()) } coAnswers {
            val canDispatch = secondArg<suspend () -> Boolean>()
            gestureEntered.countDown()
            releaseGesture.await(2, TimeUnit.SECONDS)
            val allowed = canDispatch()
            if (allowed) gestureDispatched.set(true)
            allowed
        }

        val stoppedSignal = AtomicBoolean(false)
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
                val tapRes = JSONObject(bridge.tapJson(JSONObject().put("x", 100).put("y", 200).toString()))
                assertFalse(tapRes.getBoolean("ok"))
                assertEquals("stopped", tapRes.getString("status"))
                // Attempting another action after Stop must still be rejected.
                val secondCapture = JSONObject(bridge.captureFrameJson())
                assertFalse(secondCapture.getBoolean("ok"))
                assertEquals("stopped", secondCapture.getString("status"))
                return PythonRunOutcome(status = "stopped", reason = "user_stop")
            }

            override fun stopScript(runId: String, reason: String, interrupt: Boolean) {
                stoppedSignal.set(true)
            }

            override fun isInitialized(): Boolean = true
        }

        val engine = AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            displayConfigManager = displayConfigManager,
            displayRecorder = displayRecorder,
            actionExecutor = actionExecutor,
            pythonRuntime = fakeRuntime,
        )

        assertTrue(
            engine.start(
                resultCode = Activity.RESULT_OK,
                data = Intent(),
                script = AdvancedScript(id = "s2", name = "stop_test", source = "macro.touch.tap(100, 200)"),
                templateProvider = AdvancedTemplateProvider { null },
                imageDetectorFactory = { detector },
            ),
        )

        assertTrue(gestureEntered.await(2, TimeUnit.SECONDS))
        engine.stop(AdvancedStopReason.USER_STOP)
        releaseGesture.countDown()
        assertTrue(engine.stopAndAwait(AdvancedStopReason.USER_STOP, timeoutMs = 3_000L))

        val state = engine.state.value as AdvancedExecutionState.Stopped
        assertEquals(AdvancedStopReason.USER_STOP, state.reason)
        assertTrue(stoppedSignal.get())
        assertFalse(gestureDispatched.get())
        verify(exactly = 1) { detector.close() }
        coVerify(exactly = 1) { displayRecorder.stopProjection() }
        assertTrue(engine.isIdle())
    }

    @Test
    fun `projection revocation stops run immediately and blocks further actions`() = runBlocking {
        val displayConfigManager = createDisplayConfigManager()
        lateinit var triggerRevocation: () -> Unit
        val displayRecorder = createDisplayRecorder(stoppedCallbackSlot = { triggerRevocation = it })
        val detector = createImageDetector()
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
        val runningLatch = CountDownLatch(1)
        val revocationTriggered = CountDownLatch(1)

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
                runningLatch.countDown()
                revocationTriggered.await(2, TimeUnit.SECONDS)
                val tapRes = JSONObject(bridge.tapJson(JSONObject().put("x", 100).put("y", 200).toString()))
                assertFalse(tapRes.getBoolean("ok"))
                assertEquals("stopped", tapRes.getString("status"))
                return PythonRunOutcome(status = "stopped", reason = "projection_revoked")
            }

            override fun stopScript(runId: String, reason: String, interrupt: Boolean) = Unit
            override fun isInitialized(): Boolean = true
        }

        val engine = AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            displayConfigManager = displayConfigManager,
            displayRecorder = displayRecorder,
            actionExecutor = actionExecutor,
            pythonRuntime = fakeRuntime,
        )

        assertTrue(
            engine.start(
                resultCode = Activity.RESULT_OK,
                data = Intent(),
                script = AdvancedScript(id = "s3", name = "revoke_test", source = "macro.touch.tap(100, 200)"),
                templateProvider = AdvancedTemplateProvider { null },
                imageDetectorFactory = { detector },
            ),
        )

        assertTrue(runningLatch.await(2, TimeUnit.SECONDS))
        triggerRevocation()
        revocationTriggered.countDown()

        val state = withTimeout(3_000L) {
            engine.state.first { it is AdvancedExecutionState.Stopped }
        } as AdvancedExecutionState.Stopped
        assertEquals(AdvancedStopReason.PROJECTION_REVOKED, state.reason)
        coVerify(exactly = 0) { actionExecutor.dispatchGesture(any(), any()) }
        verify(exactly = 1) { detector.close() }
        coVerify(exactly = 1) { displayRecorder.stopProjection() }
    }

    @Test
    fun `missing native detector and projection failure both clean up and allow retry`() = runBlocking {
        val displayConfigManager = createDisplayConfigManager()
        val displayRecorder = createDisplayRecorder(startRecordSuccess = false)
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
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
            ): PythonRunOutcome = PythonRunOutcome(status = "completed")
            override fun stopScript(runId: String, reason: String, interrupt: Boolean) = Unit
            override fun isInitialized(): Boolean = false
        }

        val engine = AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            displayConfigManager = displayConfigManager,
            displayRecorder = displayRecorder,
            actionExecutor = actionExecutor,
            pythonRuntime = fakeRuntime,
        )

        assertTrue(
            engine.start(
                resultCode = Activity.RESULT_OK,
                data = Intent(),
                script = AdvancedScript(id = "s4", name = "no_native", source = "pass"),
                templateProvider = AdvancedTemplateProvider { null },
                imageDetectorFactory = { null },
            ),
        )
        val failed1 = withTimeout(3_000L) {
            engine.state.first { it is AdvancedExecutionState.Failed }
        } as AdvancedExecutionState.Failed
        assertTrue(failed1.error is AdvancedRunError.NativeDetectorUnavailable)
        assertTrue(engine.isIdle())

        val detector = createImageDetector()
        assertTrue(
            engine.start(
                resultCode = Activity.RESULT_OK,
                data = Intent(),
                script = AdvancedScript(id = "s5", name = "proj_fail", source = "pass"),
                templateProvider = AdvancedTemplateProvider { null },
                imageDetectorFactory = { detector },
            ),
        )
        val failed2 = withTimeout(3_000L) {
            engine.state.first { it is AdvancedExecutionState.Failed && it.scriptId == "s5" }
        } as AdvancedExecutionState.Failed
        assertTrue(failed2.error is AdvancedRunError.ProjectionFailed)
        verify(exactly = 1) { detector.close() }
        coVerify(atLeast = 2) { displayRecorder.stopProjection() }
        assertTrue(engine.isIdle())
    }

    @Test
    fun `repeated capture enforces retained frame limit and cleans unclosed frames on failure`() = runBlocking {
        val displayConfigManager = createDisplayConfigManager()
        val displayRecorder = createDisplayRecorder()
        val detector = createImageDetector()
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
        val createdBitmaps = mutableListOf<Bitmap>()
        coEvery { displayRecorder.takeScreenshot() } answers {
            Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).also { createdBitmaps.add(it) }
        }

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
                repeat(4) {
                    val res = JSONObject(bridge.captureFrameJson())
                    assertTrue(res.getBoolean("ok"))
                }
                val fifth = JSONObject(bridge.captureFrameJson())
                assertFalse(fifth.getBoolean("ok"))
                assertEquals("error", fifth.getString("status"))
                return PythonRunOutcome(
                    status = "error",
                    errorType = "CapabilityError",
                    errorMessage = fifth.getString("message"),
                )
            }

            override fun stopScript(runId: String, reason: String, interrupt: Boolean) = Unit
            override fun isInitialized(): Boolean = true
        }

        val engine = AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            displayConfigManager = displayConfigManager,
            displayRecorder = displayRecorder,
            actionExecutor = actionExecutor,
            pythonRuntime = fakeRuntime,
        )

        assertTrue(
            engine.start(
                resultCode = Activity.RESULT_OK,
                data = Intent(),
                script = AdvancedScript(id = "s6", name = "frame_cap", source = "pass"),
                templateProvider = AdvancedTemplateProvider { null },
                imageDetectorFactory = { detector },
            ),
        )
        val failed = withTimeout(3_000L) {
            engine.state.first { it is AdvancedExecutionState.Failed }
        } as AdvancedExecutionState.Failed
        assertTrue(failed.error is AdvancedRunError.PythonRuntimeError)
        assertEquals(4, engine.getLastMetrics()?.peakRetainedFrames)
        assertTrue(createdBitmaps.all { it.isRecycled })
    }

    @Test
    fun `blocked python worker still times out grace window cleans up and becomes idle`() = runBlocking {
        val displayConfigManager = createDisplayConfigManager()
        val displayRecorder = createDisplayRecorder()
        val detector = createImageDetector()
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
        val entered = CountDownLatch(1)
        val releaseBlockedWorker = CountDownLatch(1)
        val stopCalls = AtomicInteger(0)

        val blockingRuntime = object : PythonRuntime {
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
                entered.countDown()
                releaseBlockedWorker.await(10, TimeUnit.SECONDS)
                return PythonRunOutcome(status = "completed")
            }

            override fun stopScript(runId: String, reason: String, interrupt: Boolean) {
                stopCalls.incrementAndGet()
            }
            override fun isInitialized(): Boolean = true
        }

        val engine = AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            displayConfigManager = displayConfigManager,
            displayRecorder = displayRecorder,
            actionExecutor = actionExecutor,
            pythonRuntime = blockingRuntime,
        )

        try {
            assertTrue(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = AdvancedScript(id = "s7", name = "blocked_c_call", source = "pass"),
                    templateProvider = AdvancedTemplateProvider { null },
                    imageDetectorFactory = { detector },
                ),
            )
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(engine.stopAndAwait(AdvancedStopReason.USER_STOP, timeoutMs = 2_000L))
            val state = engine.state.value as AdvancedExecutionState.Stopped
            assertEquals(AdvancedStopReason.USER_STOP, state.reason)
            assertTrue(engine.isIdle())
            // Worker is still blocked in C/host code, so quiescence blocks overlapping Advanced runs.
            assertFalse(engine.isQuiescent())
            assertTrue(stopCalls.get() > 1)
            assertFalse(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = AdvancedScript(id = "s7-overlap", name = "blocked_overlap", source = "pass"),
                    templateProvider = AdvancedTemplateProvider { null },
                    imageDetectorFactory = { detector },
                ),
            )
            verify(exactly = 1) { detector.close() }
            coVerify(exactly = 1) { displayRecorder.stopProjection() }

            releaseBlockedWorker.countDown()
            withTimeout(2_000L) {
                while (!engine.isQuiescent()) delay(10L)
            }
            assertTrue(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = AdvancedScript(id = "s7-after", name = "after_quiesce", source = "pass"),
                    templateProvider = AdvancedTemplateProvider { null },
                    imageDetectorFactory = { detector },
                ),
            )
        } finally {
            releaseBlockedWorker.countDown()
        }
    }

    @Test
    fun `stuck native image detector stops projection wakes bridge and defers close until quiescence`(): Unit = runBlocking {
        val displayConfigManager = createDisplayConfigManager()
        val displayRecorder = createDisplayRecorder()
        val detectEntered = CountDownLatch(1)
        val releaseNativeDetect = CountDownLatch(1)
        val detectorClosedThread = java.util.concurrent.atomic.AtomicReference<Long?>(null)
        val detectThread = java.util.concurrent.atomic.AtomicReference<Long?>(null)
        val detector = mockk<ImageDetector>(relaxed = true) {
            every { detectImage(any(), any(), any(), any(), any()) } answers {
                detectThread.set(Thread.currentThread().id)
                detectEntered.countDown()
                releaseNativeDetect.await(10, TimeUnit.SECONDS)
                DetectionResult(isDetected = false)
            }
            every { close() } answers {
                detectorClosedThread.set(Thread.currentThread().id)
                Unit
            }
        }
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
        val templateBitmap = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
        val bridgeReturnedAfterStop = AtomicBoolean(false)
        val retryRun = AtomicBoolean(false)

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
            ): PythonRunOutcome {
                val res = JSONObject(bridge.findImageJson(JSONObject().put("template", "btn").toString()))
                return if (!retryRun.get()) {
                    assertFalse(res.getBoolean("ok"))
                    assertEquals("stopped", res.getString("status"))
                    bridgeReturnedAfterStop.set(true)
                    PythonRunOutcome(status = "stopped", reason = "user_stop")
                } else {
                    assertTrue(res.getBoolean("ok"))
                    PythonRunOutcome(status = "completed")
                }
            }

            override fun stopScript(runId: String, reason: String, interrupt: Boolean) = Unit
            override fun isInitialized(): Boolean = true
        }

        val engine = AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            displayConfigManager = displayConfigManager,
            displayRecorder = displayRecorder,
            actionExecutor = actionExecutor,
            pythonRuntime = runtime,
        )

        try {
            assertTrue(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = AdvancedScript(id = "s9", name = "stuck_native", source = "pass"),
                    templateProvider = AdvancedTemplateProvider { templateBitmap },
                    imageDetectorFactory = { detector },
                ),
            )
            assertTrue(detectEntered.await(2, TimeUnit.SECONDS))
            // Must finish teardown cleanly within timeout even while native detectImage() blocks MacrionAdvDetector.
            assertTrue(engine.stopAndAwait(AdvancedStopReason.USER_STOP, timeoutMs = 2_000L))
            assertTrue(bridgeReturnedAfterStop.get())
            coVerify(exactly = 1) { displayRecorder.stopProjection() }
            // Native detector must NOT be closed prematurely while detectImage() is still running.
            verify(exactly = 0) { detector.close() }
            assertFalse(engine.isQuiescent())

            val secondDetector = createImageDetector()
            assertFalse(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = AdvancedScript(id = "s9-overlap", name = "overlap", source = "pass"),
                    templateProvider = AdvancedTemplateProvider { templateBitmap },
                    imageDetectorFactory = { secondDetector },
                ),
            )

            releaseNativeDetect.countDown()
            withTimeout(2_000L) {
                while (!engine.isQuiescent()) delay(10L)
            }
            verify(exactly = 1) { detector.close() }
            assertEquals(detectThread.get(), detectorClosedThread.get())
            retryRun.set(true)
            assertTrue(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = AdvancedScript(id = "s9-retry", name = "after_native_quiesce", source = "pass"),
                    templateProvider = AdvancedTemplateProvider { templateBitmap },
                    imageDetectorFactory = { secondDetector },
                ),
            )
            withTimeout(3_000L) {
                engine.state.first { it is AdvancedExecutionState.Completed && it.scriptId == "s9-retry" }
            }
        } finally {
            releaseNativeDetect.countDown()
        }
    }

    @Test
    fun `long gesture capability wakes immediately on stop with zero late dispatch`() = runBlocking {
        val displayConfigManager = createDisplayConfigManager()
        val displayRecorder = createDisplayRecorder()
        val detector = createImageDetector()
        val gestureEntered = CountDownLatch(1)
        val gestureDispatchedAfterStop = AtomicBoolean(false)
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
        coEvery { actionExecutor.dispatchGesture(any(), any()) } coAnswers {
            val canDispatch = secondArg<suspend () -> Boolean>()
            gestureEntered.countDown()
            delay(10_000L)
            if (canDispatch()) gestureDispatchedAfterStop.set(true)
            false
        }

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
            ): PythonRunOutcome {
                val res = JSONObject(
                    bridge.swipeJson(
                        JSONObject()
                            .put("startX", 100)
                            .put("startY", 200)
                            .put("endX", 500)
                            .put("endY", 200)
                            .put("durationMs", 60_000L)
                            .toString(),
                    ),
                )
                assertFalse(res.getBoolean("ok"))
                assertEquals("stopped", res.getString("status"))
                return PythonRunOutcome(status = "stopped", reason = "user_stop")
            }

            override fun stopScript(runId: String, reason: String, interrupt: Boolean) = Unit
            override fun isInitialized(): Boolean = true
        }

        val engine = AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            displayConfigManager = displayConfigManager,
            displayRecorder = displayRecorder,
            actionExecutor = actionExecutor,
            pythonRuntime = runtime,
        )

        assertTrue(
            engine.start(
                resultCode = Activity.RESULT_OK,
                data = Intent(),
                script = AdvancedScript(id = "s10", name = "long_swipe_stop", source = "pass"),
                templateProvider = AdvancedTemplateProvider { null },
                imageDetectorFactory = { detector },
            ),
        )
        assertTrue(gestureEntered.await(2, TimeUnit.SECONDS))
        // 60s swipe has a 121.5s bridge timeout, yet stopAndAwait must return in well under 1s.
        assertTrue(engine.stopAndAwait(AdvancedStopReason.USER_STOP, timeoutMs = 1_500L))
        assertTrue(engine.isQuiescent())
        assertFalse(gestureDispatchedAfterStop.get())
    }

    @Test
    fun `stalled projection stop still reaches terminal stopped state without deadlock and blocks overlap until quiescent`(): Unit = runBlocking {
        val displayConfigManager = createDisplayConfigManager()
        val releaseStopProjection = CountDownLatch(1)
        val stopProjectionEntered = CountDownLatch(1)
        val displayRecorder = createDisplayRecorder()
        coEvery { displayRecorder.stopProjection() } coAnswers {
            stopProjectionEntered.countDown()
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                releaseStopProjection.await(10, TimeUnit.SECONDS)
            }
        }
        val detector = createImageDetector()
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
        val started = CountDownLatch(1)
        val releaseRun = CountDownLatch(1)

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
            ): PythonRunOutcome {
                started.countDown()
                releaseRun.await(2, TimeUnit.SECONDS)
                return PythonRunOutcome(status = "stopped", reason = "user_stop")
            }

            override fun stopScript(runId: String, reason: String, interrupt: Boolean) {
                releaseRun.countDown()
            }
            override fun isInitialized(): Boolean = true
        }

        val engine = AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            displayConfigManager = displayConfigManager,
            displayRecorder = displayRecorder,
            actionExecutor = actionExecutor,
            pythonRuntime = runtime,
        )

        try {
            assertTrue(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = AdvancedScript(id = "s11", name = "stalled_proj_stop", source = "pass"),
                    templateProvider = AdvancedTemplateProvider { null },
                    imageDetectorFactory = { detector },
                ),
            )
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertTrue(engine.stopAndAwait(AdvancedStopReason.USER_STOP, timeoutMs = 2_000L))
            assertTrue(stopProjectionEntered.await(1, TimeUnit.SECONDS))
            assertTrue(engine.state.value is AdvancedExecutionState.Stopped)
            assertTrue(engine.isIdle())
            assertFalse(engine.isQuiescent())
            assertFalse(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = AdvancedScript(id = "s11-overlap", name = "overlap", source = "pass"),
                    templateProvider = AdvancedTemplateProvider { null },
                    imageDetectorFactory = { detector },
                ),
            )

            releaseStopProjection.countDown()
            withTimeout(2_000L) {
                while (!engine.isQuiescent()) delay(10L)
            }
            assertTrue(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = AdvancedScript(id = "s11-retry", name = "after_proj_stop", source = "pass"),
                    templateProvider = AdvancedTemplateProvider { null },
                    imageDetectorFactory = { detector },
                ),
            )
            withTimeout(3_000L) {
                engine.state.first { it is AdvancedExecutionState.Stopped && it.scriptId == "s11-retry" }
            }
        } finally {
            releaseRun.countDown()
            releaseStopProjection.countDown()
        }
    }

    @Test
    fun `image detector calls share one pinned thread and stale geometry match tap is rejected`() = runBlocking {
        val displayConfigManager = createDisplayConfigManager()
        val listenerSlot = slot<(android.content.Context) -> Unit>()
        every { displayConfigManager.addDisplayGeometryListener(capture(listenerSlot)) } returns Unit
        val displayRecorder = createDisplayRecorder()
        val detectorThreads = mutableSetOf<Long>()
        val detector = mockk<ImageDetector>(relaxed = true) {
            every { init() } answers { detectorThreads.add(Thread.currentThread().id); Unit }
            every { setScreenBitmap(any(), any()) } answers { detectorThreads.add(Thread.currentThread().id); Unit }
            every { detectImage(any(), any(), any(), any(), any()) } answers {
                detectorThreads.add(Thread.currentThread().id)
                DetectionResult(isDetected = true, confidenceRate = 0.95, position = Point(500, 1050), size = Point(80, 40))
            }
            every { close() } answers { detectorThreads.add(Thread.currentThread().id); Unit }
        }
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
        val templateBitmap = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)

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
                val matchRes = JSONObject(bridge.findImageJson(JSONObject().put("template", "btn").toString()))
                val match = matchRes.getJSONObject("data")
                val geoGen = match.getLong("geometryGen")
                // Simulate rotation/geometry change before tapping the stale match.
                listenerSlot.captured.invoke(mockk(relaxed = true))
                val tapRes = JSONObject(
                    bridge.tapJson(
                        JSONObject()
                            .put("x", match.getInt("clickX"))
                            .put("y", match.getInt("clickY"))
                            .put("geometryGen", geoGen)
                            .toString(),
                    ),
                )
                assertFalse(tapRes.getBoolean("ok"))
                assertEquals("error", tapRes.getString("status"))
                return PythonRunOutcome(status = "completed")
            }

            override fun stopScript(runId: String, reason: String, interrupt: Boolean) = Unit
            override fun isInitialized(): Boolean = true
        }

        val engine = AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            displayConfigManager = displayConfigManager,
            displayRecorder = displayRecorder,
            actionExecutor = actionExecutor,
            pythonRuntime = fakeRuntime,
        )

        assertTrue(
            engine.start(
                resultCode = Activity.RESULT_OK,
                data = Intent(),
                script = AdvancedScript(id = "s8", name = "pin_and_geo", source = "pass"),
                templateProvider = AdvancedTemplateProvider { templateBitmap },
                imageDetectorFactory = { detector },
            ),
        )
        withTimeout(5_000L) {
            engine.state.first { it is AdvancedExecutionState.Completed }
        }
        assertEquals(1, detectorThreads.size)
        coVerify(exactly = 0) { actionExecutor.dispatchGesture(any(), any()) }
    }

    @Test
    fun `batch findImagesJson reuses single bitmap lock reduces captures and enforces bounds and stop`() = runBlocking {
        val displayConfigManager = createDisplayConfigManager()
        val displayRecorder = createDisplayRecorder()
        val setBitmapCalls = AtomicInteger(0)
        val releaseBitmapCalls = AtomicInteger(0)
        val detectCalls = AtomicInteger(0)
        val recordedAreas = mutableListOf<Rect>()
        val detector = mockk<ImageDetector>(relaxed = true) {
            every { setScreenBitmap(any(), any()) } answers { setBitmapCalls.incrementAndGet(); Unit }
            every { releaseScreenBitmap(any()) } answers { releaseBitmapCalls.incrementAndGet(); Unit }
            every { detectImage(any(), any(), any(), any(), any()) } answers {
                val n = detectCalls.incrementAndGet()
                recordedAreas.add(Rect(arg<Rect>(3)))
                // Simulate hits on t3 (index 2 in batch or 3rd call in baseline) cleanly.
                if (n % 3 == 0) {
                    DetectionResult(isDetected = true, confidenceRate = 0.93, position = Point(500, 1050), size = Point(80, 40))
                } else {
                    DetectionResult(isDetected = false)
                }
            }
        }
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
        val templateBitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val metricsLines = mutableListOf<String>()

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
                val roi = JSONObject().put("left", 100).put("top", 200).put("right", 900).put("bottom", 1200)
                val targets = listOf("t1", "t2", "t3", "t4")

                // Baseline: 4 sequential live queries (early exit after t3 hits).
                val baselineStartNs = System.nanoTime()
                for (tpl in targets) {
                    val res = JSONObject(
                        bridge.findImageJson(JSONObject().put("template", tpl).put("region", roi).toString()),
                    )
                    if (res.getJSONObject("data").getBoolean("found")) break
                }
                val baselineNs = System.nanoTime() - baselineStartNs
                val baselineSets = setBitmapCalls.get()
                val baselineReleases = releaseBitmapCalls.get()
                val baselineDetects = detectCalls.get()

                // Batch workload: single live capture, single setScreenBitmap/releaseScreenBitmap, short-circuit OR.
                setBitmapCalls.set(0)
                releaseBitmapCalls.set(0)
                detectCalls.set(0)
                recordedAreas.clear()

                val batchStartNs = System.nanoTime()
                val reqArray = org.json.JSONArray().apply {
                    for (tpl in targets) {
                        put(JSONObject().put("template", tpl).put("region", roi))
                    }
                }
                val batchEnv = JSONObject(
                    bridge.findImagesJson(
                        JSONObject()
                            .put("stopOnFirst", true)
                            .put("requests", reqArray)
                            .toString(),
                    ),
                )
                val batchNs = System.nanoTime() - batchStartNs

                assertTrue(batchEnv.getBoolean("ok"))
                val results = batchEnv.getJSONObject("data").getJSONArray("results")
                assertEquals(3, results.length())
                assertEquals("t3", results.getJSONObject(2).getString("template"))
                assertTrue(results.getJSONObject(2).getBoolean("found"))

                // Out-of-bounds region on a retained frame must fail cleanly without leaking frame lock or slot.
                val frameEnv = JSONObject(bridge.captureFrameJson())
                val frameId = frameEnv.getJSONObject("data").getString("frameId")
                val oobArray = org.json.JSONArray().put(
                    JSONObject()
                        .put("template", "t1")
                        .put("region", JSONObject().put("left", 0).put("top", 0).put("right", 2000).put("bottom", 500)),
                )
                val oobRes = JSONObject(
                    bridge.findImagesJson(
                        JSONObject().put("frameId", frameId).put("requests", oobArray).toString(),
                    ),
                )
                assertFalse(oobRes.getBoolean("ok"))
                assertEquals("invalid_argument", oobRes.getString("code"))
                assertTrue(bridge.releaseFrame(frameId))

                val line = "baseline(sets=$baselineSets,rel=$baselineReleases,det=$baselineDetects,us=${baselineNs / 1000}) " +
                    "batch(sets=${setBitmapCalls.get()},rel=${releaseBitmapCalls.get()},det=${detectCalls.get()},us=${batchNs / 1000})"
                metricsLines += line
                onLog(line)
                return PythonRunOutcome(status = "completed", logs = listOf(line))
            }

            override fun stopScript(runId: String, reason: String, interrupt: Boolean) = Unit
            override fun isInitialized(): Boolean = true
        }

        val engine = AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            displayConfigManager = displayConfigManager,
            displayRecorder = displayRecorder,
            actionExecutor = actionExecutor,
            pythonRuntime = fakeRuntime,
        )

        assertTrue(
            engine.start(
                resultCode = Activity.RESULT_OK,
                data = Intent(),
                script = AdvancedScript(id = "s-batch", name = "batch_metrics", source = "pass"),
                templateProvider = AdvancedTemplateProvider { templateBitmap },
                imageDetectorFactory = { detector },
            ),
        )

        withTimeout(5_000L) {
            engine.state.first { it is AdvancedExecutionState.Completed }
        }

        assertEquals(listOf(Rect(100, 200, 900, 1200), Rect(100, 200, 900, 1200), Rect(100, 200, 900, 1200)), recordedAreas)
        // Baseline: 3 captures; Batch live query: 1 capture; plus 1 retained frame capture = 5 total captures.
        assertEquals(5L, engine.getLastMetrics()?.totalCaptures)
        assertTrue(metricsLines.single().contains("sets=3,rel=3,det=3"))
        assertTrue(metricsLines.single().contains("batch(sets=1,rel=1,det=3"))
    }

    @Test
    fun `explicit stop mid-batch halts remaining detections releases bitmap and prevents tap`() = runBlocking {
        val displayConfigManager = createDisplayConfigManager()
        val displayRecorder = createDisplayRecorder()
        val detectCount = AtomicInteger(0)
        val releaseBitmapCount = AtomicInteger(0)
        lateinit var engine: AdvancedEngine

        val detector = mockk<ImageDetector>(relaxed = true) {
            every { releaseScreenBitmap(any()) } answers { releaseBitmapCount.incrementAndGet(); Unit }
            every { detectImage(any(), any(), any(), any(), any()) } answers {
                if (detectCount.incrementAndGet() == 1) {
                    engine.stop(AdvancedStopReason.USER_STOP)
                }
                DetectionResult(isDetected = false)
            }
        }
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
        val templateBitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)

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
                val reqArray = org.json.JSONArray()
                    .put(JSONObject().put("template", "a"))
                    .put(JSONObject().put("template", "b"))
                val res = JSONObject(bridge.findImagesJson(JSONObject().put("requests", reqArray).toString()))
                assertFalse(res.getBoolean("ok"))
                assertEquals("stopped", res.getString("status"))
                val tapRes = JSONObject(bridge.tapJson(JSONObject().put("x", 10).put("y", 10).toString()))
                assertFalse(tapRes.getBoolean("ok"))
                assertEquals("stopped", tapRes.getString("status"))
                return PythonRunOutcome(status = "stopped", reason = "user_stop")
            }

            override fun stopScript(runId: String, reason: String, interrupt: Boolean) = Unit
            override fun isInitialized(): Boolean = true
        }

        engine = AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            displayConfigManager = displayConfigManager,
            displayRecorder = displayRecorder,
            actionExecutor = actionExecutor,
            pythonRuntime = fakeRuntime,
        )

        assertTrue(
            engine.start(
                resultCode = Activity.RESULT_OK,
                data = Intent(),
                script = AdvancedScript(id = "s-batch-stop", name = "batch_stop", source = "pass"),
                templateProvider = AdvancedTemplateProvider { templateBitmap },
                imageDetectorFactory = { detector },
            ),
        )
        withTimeout(5_000L) {
            engine.state.first { it is AdvancedExecutionState.Stopped }
        }
        assertEquals(1, detectCount.get())
        assertEquals(1, releaseBitmapCount.get())
        coVerify(exactly = 0) { actionExecutor.dispatchGesture(any(), any()) }
    }

    @Test
    fun `color and lazy OCR reuse retained frame reject missing models and enforce rotation safety`() = runBlocking {
        val displayConfigManager = createDisplayConfigManager()
        val listenerSlot = slot<(android.content.Context) -> Unit>()
        every { displayConfigManager.addDisplayGeometryListener(capture(listenerSlot)) } returns Unit
        val displayRecorder = createDisplayRecorder()
        val ocrRepo = mockk<OCRModelsRepository> {
            coEvery { getDetectionModelPath() } returns "/models/detect"
            coEvery { getRecognitionModelPath(OCRAlphabet.LATIN) } returns "/models/latin"
            coEvery { getRecognitionModelPath(OCRAlphabet.JAPANESE) } returns null
        }

        val ocrLoadThreads = mutableSetOf<Long>()
        val detector = mockk<ImageDetector>(relaxed = true) {
            every { loadTextDetectionModels(any(), any()) } answers {
                ocrLoadThreads.add(Thread.currentThread().id)
                true
            }
            every { detectColor(any(), any(), any()) } returns DetectionResult(
                isDetected = true,
                confidenceRate = 0.97,
                position = Point(200, 300),
                size = Point(80, 60),
            )
            every { detectText(any(), any(), any(), any()) } answers {
                val query = firstArg<String>()
                DetectionResult(
                    isDetected = query == "PLAY",
                    confidenceRate = if (query == "PLAY") 92.0 else 0.0,
                    position = Point(700, 1850),
                    size = Point(160, 50),
                    recognizedText = "PLAY NOW",
                    ocrCandidates = listOf(
                        OcrCandidateBox(
                            bounds = Rect(620, 1825, 780, 1875),
                            text = "PLAY NOW",
                            recognitionConfidence = 0.94,
                            matchScore = 100.0,
                        ),
                    ),
                )
            }
            every { detectNumber(any(), any(), any()) } returns DetectionResult(
                isDetected = true,
                confidenceRate = 91.0,
                position = Point(300, 1830),
                size = Point(90, 40),
                numberDetected = 42.5,
                recognizedText = "42.5",
                ocrCandidates = listOf(
                    OcrCandidateBox(
                        bounds = Rect(255, 1810, 345, 1850),
                        text = "42.5",
                        recognitionConfidence = 0.91,
                        matchScore = 91.0,
                    ),
                ),
            )
        }
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)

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
                // Before any OCR call, native models are not initialized yet (lazy load).
                verify(exactly = 0) { detector.loadTextDetectionModels(any(), any()) }

                val frameId = JSONObject(bridge.captureFrameJson()).getJSONObject("data").getString("frameId")
                val roi = JSONObject().put("left", 100).put("top", 200).put("right", 900).put("bottom", 1950)

                val colorRes = JSONObject(
                    bridge.findColorJson(
                        JSONObject().put("frameId", frameId).put("color", 0x2EAF50).put("region", roi).put("threshold", 8).toString(),
                    ),
                )
                assertTrue(colorRes.getBoolean("ok"))
                assertEquals(0.97, colorRes.getJSONObject("data").getDouble("score"), 0.001)

                val numRes = JSONObject(
                    bridge.findNumberJson(
                        JSONObject().put("frameId", frameId).put("region", roi).put("format", "dot").toString(),
                    ),
                )
                assertTrue(numRes.getBoolean("ok"))
                val numData = numRes.getJSONObject("data")
                assertEquals(42.5, numData.getDouble("value"), 0.001)
                assertEquals(0.91, numData.getJSONArray("candidates").getJSONObject(0).getDouble("score"), 0.001)

                val textRes = JSONObject(
                    bridge.findTextJson(
                        JSONObject().put("frameId", frameId).put("region", roi).put("text", "PLAY").toString(),
                    ),
                )
                assertTrue(textRes.getBoolean("ok"))
                val textData = textRes.getJSONObject("data")
                assertTrue(textData.getBoolean("found"))
                assertEquals("PLAY NOW", textData.getString("text"))
                assertEquals(1.0, textData.getJSONArray("candidates").getJSONObject(0).getDouble("score"), 0.001)

                // Read-only OCR captures candidate text without requiring a target match string.
                val readRes = JSONObject(
                    bridge.findTextJson(
                        JSONObject().put("frameId", frameId).put("region", roi).put("readOnly", true).toString(),
                    ),
                )
                assertTrue(readRes.getBoolean("ok"))
                assertEquals("PLAY NOW", readRes.getJSONObject("data").getString("text"))

                // Uninstalled non-Latin model reports capability error cleanly instead of downloading.
                val missingAlphabetRes = JSONObject(
                    bridge.findTextJson(
                        JSONObject()
                            .put("frameId", frameId)
                            .put("region", roi)
                            .put("text", "開始")
                            .put("alphabet", "JAPANESE")
                            .toString(),
                    ),
                )
                assertFalse(missingAlphabetRes.getBoolean("ok"))
                assertEquals("error", missingAlphabetRes.getString("status"))
                assertEquals("capability_error", missingAlphabetRes.getString("code"))

                assertTrue(bridge.releaseFrame(frameId))

                // Rotation invalidates the text match's geometryGen before tapJson dispatches.
                listenerSlot.captured.invoke(mockk(relaxed = true))
                val tapRes = JSONObject(
                    bridge.tapJson(
                        JSONObject()
                            .put("x", textData.getInt("clickX"))
                            .put("y", textData.getInt("clickY"))
                            .put("geometryGen", textData.getLong("geometryGen"))
                            .toString(),
                    ),
                )
                assertFalse(tapRes.getBoolean("ok"))
                return PythonRunOutcome(status = "completed")
            }

            override fun stopScript(runId: String, reason: String, interrupt: Boolean) = Unit
            override fun isInitialized(): Boolean = true
        }

        val engine = AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            displayConfigManager = displayConfigManager,
            displayRecorder = displayRecorder,
            actionExecutor = actionExecutor,
            pythonRuntime = fakeRuntime,
            ocrModelsRepository = ocrRepo,
        )

        assertTrue(
            engine.start(
                resultCode = Activity.RESULT_OK,
                data = Intent(),
                script = AdvancedScript(id = "s-parity", name = "color_ocr_parity", source = "pass"),
                templateProvider = AdvancedTemplateProvider { null },
                imageDetectorFactory = { detector },
            ),
        )
        withTimeout(5_000L) {
            engine.state.first { it is AdvancedExecutionState.Completed }
        }

        // Single retained Frame capture reused across color + number + text + readOnly queries.
        assertEquals(1L, engine.getLastMetrics()?.totalCaptures)
        // Bundled LATIN model initialized lazily once on the pinned detector thread.
        verify(exactly = 1) { detector.loadTextDetectionModels("/models/detect", mapOf("LATIN" to "/models/latin")) }
        assertEquals(1, ocrLoadThreads.size)
        verify(exactly = 1) { detector.detectNumber(Rect(100, 200, 900, 1950), 80, NumberFormatType.DOT_DECIMAL) }
        verify(exactly = 1) { detector.detectText("PLAY", "LATIN", Rect(100, 200, 900, 1950), 85) }
        verify(exactly = 1) { detector.detectText("", "LATIN", Rect(100, 200, 900, 1950), 85) }
        coVerify(exactly = 0) { actionExecutor.dispatchGesture(any(), any()) }
    }

    @Test
    fun `setTextJson dispatches on main thread, rejects invalid payloads cleanly, and records stopDurationMs`() = runBlocking {
        val displayConfigManager = createDisplayConfigManager()
        val displayRecorder = createDisplayRecorder()
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
        val mainLooperThread = android.os.Looper.getMainLooper().thread
        val executedThreads = mutableListOf<Thread>()
        every { actionExecutor.writeTextOnFocusedItem(any(), any()) } answers {
            executedThreads.add(Thread.currentThread())
            secondArg<Boolean>() || firstArg<String>().isNotEmpty()
        }

        val detector = mockk<ImageDetector>(relaxed = true)

        val stopLatch = CountDownLatch(1)
        val stopTriggered = AtomicBoolean(false)
        lateinit var capturedBridge: AdvancedCapabilityBridge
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
                capturedBridge = bridge
                val okRes = JSONObject(
                    bridge.setTextJson(
                        JSONObject().put("text", "Café 日本語 🎉").put("submit", true).toString(),
                    ),
                )
                assertTrue(okRes.getBoolean("ok"))
                assertTrue(okRes.getJSONObject("data").getBoolean("completed"))

                val emptyClear = JSONObject(
                    bridge.setTextJson(
                        JSONObject().put("text", "").put("submit", false).toString(),
                    ),
                )
                assertTrue(emptyClear.getBoolean("ok"))
                assertFalse(emptyClear.getJSONObject("data").getBoolean("completed"))

                val badSubmit = JSONObject(
                    bridge.setTextJson("""{"text":"TopSecretValue","submit":"yes"}"""),
                )
                assertFalse(badSubmit.getBoolean("ok"))
                assertEquals("invalid_argument", badSubmit.getString("code"))
                assertFalse(badSubmit.toString().contains("TopSecretValue"))

                val malformed = JSONObject(bridge.setTextJson("{not-json-TopSecretValue"))
                assertFalse(malformed.getBoolean("ok"))
                assertEquals("invalid_argument", malformed.getString("code"))
                assertFalse(malformed.toString().contains("TopSecretValue"))

                stopTriggered.set(true)
                stopLatch.await(3, TimeUnit.SECONDS)
                val postStop = JSONObject(
                    bridge.setTextJson(JSONObject().put("text", "LateInput").toString()),
                )
                assertFalse(postStop.getBoolean("ok"))
                assertEquals("stopped", postStop.getString("status"))
                return PythonRunOutcome(status = "stopped", reason = "user_stop")
            }

            override fun stopScript(runId: String, reason: String, interrupt: Boolean) {
                stopLatch.countDown()
            }

            override fun isInitialized(): Boolean = true
        }

        val engine = AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            displayConfigManager = displayConfigManager,
            displayRecorder = displayRecorder,
            actionExecutor = actionExecutor,
            pythonRuntime = fakeRuntime,
        )

        assertTrue(
            engine.start(
                resultCode = Activity.RESULT_OK,
                data = Intent(),
                script = AdvancedScript(id = "s-text", name = "set_text", source = "pass"),
                templateProvider = AdvancedTemplateProvider { null },
                imageDetectorFactory = { detector },
            ),
        )
        withTimeout(5_000L) {
            while (!stopTriggered.get()) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertTrue(engine.stopAndAwait(AdvancedStopReason.USER_STOP, timeoutMs = 5_000L))
        val stopped = engine.state.value as AdvancedExecutionState.Stopped
        val metrics = engine.getLastMetrics()
        assertNotNull(metrics)
        val stopMs = metrics?.stopDurationMs
        assertNotNull(stopMs)
        assertTrue(stopMs!! <= metrics.totalDurationMs)
        assertTrue(stopMs <= stopped.durationMs)
        assertEquals(listOf(mainLooperThread, mainLooperThread), executedThreads)
        verify(exactly = 1) { actionExecutor.writeTextOnFocusedItem("Café 日本語 🎉", true) }
        verify(exactly = 1) { actionExecutor.writeTextOnFocusedItem("", false) }
        verify(exactly = 0) { actionExecutor.writeTextOnFocusedItem("LateInput", any()) }
    }

    @Test
    fun `saveFrameJson reuses retained frame, enforces containment symlinks and retention, and cleans up on stop`() = runBlocking {
        val tempRoot = java.nio.file.Files.createTempDirectory("adv-save-frame-test").toFile()
        val dataDir = java.io.File(tempRoot, "data").apply { mkdirs() }
        val logDir = java.io.File(tempRoot, "log").apply { mkdirs() }
        val externalDir = java.io.File(tempRoot, "outside").apply { mkdirs() }
        try {
            val displayConfigManager = createDisplayConfigManager(width = 160, height = 120)
            val captureCount = AtomicInteger(0)
            val screenBitmap = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888).apply {
                eraseColor(android.graphics.Color.rgb(12, 34, 56))
            }
            val displayRecorder = createDisplayRecorder(screenBitmap = screenBitmap)
            coEvery { displayRecorder.takeScreenshot() } answers {
                captureCount.incrementAndGet()
                Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(android.graphics.Color.rgb(12, 34, 56))
                }
            }
            val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
            val detector = mockk<ImageDetector>(relaxed = true)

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
                    val frameEnv = JSONObject(bridge.captureFrameJson())
                    val frameId = frameEnv.getJSONObject("data").getString("frameId")

                    // Save retained frame as PNG inside log/frames without an extra capture.
                    val savedRetained = JSONObject(
                        bridge.saveFrameJson(
                            JSONObject()
                                .put("frameId", frameId)
                                .put("location", "log")
                                .put("path", "diag/step1.png")
                                .toString(),
                        ),
                    )
                    assertTrue(savedRetained.getBoolean("ok"))
                    val retainedData = savedRetained.getJSONObject("data")
                    assertEquals("frames/diag/step1.png", retainedData.getString("relativePath"))
                    val savedFile = java.io.File(retainedData.getString("path"))
                    assertTrue(savedFile.isFile)
                    assertTrue(savedFile.length() > 0L)

                    // Save 21 additional retained frames into data/frames to exercise 20-file retention cap without extra captures.
                    val preDataFrames = java.io.File(dataDir, "frames").apply { mkdirs() }
                    java.io.File(preDataFrames, ".tmp-stale.part").writeText("stale")
                    val escapeLink = java.io.File(preDataFrames, "sym_escape")
                    java.nio.file.Files.createSymbolicLink(escapeLink.toPath(), externalDir.toPath())

                    val escapedRes = JSONObject(
                        bridge.saveFrameJson(
                            JSONObject()
                                .put("frameId", frameId)
                                .put("location", "data")
                                .put("path", "../escape.png")
                                .toString(),
                        ),
                    )
                    assertFalse(escapedRes.getBoolean("ok"))
                    assertEquals("invalid_argument", escapedRes.getString("code"))

                    val symlinkRes = JSONObject(
                        bridge.saveFrameJson(
                            JSONObject()
                                .put("frameId", frameId)
                                .put("location", "data")
                                .put("path", "sym_escape/leak.png")
                                .toString(),
                        ),
                    )
                    assertFalse(symlinkRes.getBoolean("ok"))
                    assertFalse(java.io.File(externalDir, "leak.png").exists())

                    val tmpPrefixRes = JSONObject(
                        bridge.saveFrameJson(
                            JSONObject()
                                .put("frameId", frameId)
                                .put("location", "data")
                                .put("path", ".tmp-forbidden.png")
                                .toString(),
                        ),
                    )
                    assertFalse(tmpPrefixRes.getBoolean("ok"))
                    assertEquals("invalid_argument", tmpPrefixRes.getString("code"))

                    for (i in 1..22) {
                        val iterSave = JSONObject(
                            bridge.saveFrameJson(
                                JSONObject()
                                    .put("frameId", frameId)
                                    .put("location", "data")
                                    .put("format", "jpeg")
                                    .put("quality", 80)
                                    .put("path", "batch/shot_${"%02d".format(i)}.jpg")
                                    .toString(),
                            ),
                        )
                        assertTrue(iterSave.getBoolean("ok"))
                        java.io.File(iterSave.getJSONObject("data").getString("path"))
                            .setLastModified(1_000_000L + i * 1_000L)
                    }

                    assertTrue(bridge.releaseFrame(frameId))
                    val afterClose = JSONObject(
                        bridge.saveFrameJson(JSONObject().put("frameId", frameId).toString()),
                    )
                    assertFalse(afterClose.getBoolean("ok"))
                    return PythonRunOutcome(status = "completed")
                }

                override fun stopScript(runId: String, reason: String, interrupt: Boolean) = Unit
                override fun isInitialized(): Boolean = true
            }

            val engine = AdvancedEngine(
                ioDispatcher = Dispatchers.IO,
                displayConfigManager = displayConfigManager,
                displayRecorder = displayRecorder,
                actionExecutor = actionExecutor,
                pythonRuntime = fakeRuntime,
            )

            assertTrue(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = AdvancedScript(
                        id = "s-save",
                        name = "save_frame",
                        source = "pass",
                        dataDir = dataDir,
                        logDir = logDir,
                    ),
                    templateProvider = AdvancedTemplateProvider { null },
                    imageDetectorFactory = { detector },
                ),
            )
            withTimeout(5_000L) {
                engine.state.first { it is AdvancedExecutionState.Completed }
            }

            // Only 1 screen capture across all retained saves; stale temp purged; max 20 retained files in data/frames.
            assertEquals(1, captureCount.get())
            assertEquals(1L, engine.getLastMetrics()?.totalCaptures)
            val dataFramesDir = java.io.File(dataDir, "frames")
            assertFalse(java.io.File(dataFramesDir, ".tmp-stale.part").exists())
            val storedJpgs = java.io.File(dataFramesDir, "batch").listFiles().orEmpty().filter { it.isFile }
            assertEquals(20, storedJpgs.size)
            assertFalse(storedJpgs.any { it.name == "shot_01.jpg" })
            assertTrue(storedJpgs.any { it.name == "shot_22.jpg" })
            assertTrue(engine.isQuiescent())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `live saveFrameJson recycles owned copies across capture and stop`() = runBlocking {
        val sharedRecorderBitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val displayConfigManager = createDisplayConfigManager()
        val displayRecorder = createDisplayRecorder(screenBitmap = sharedRecorderBitmap)
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
        val detector = createImageDetector(found = true)
        val savedCopy = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val retainedCopy = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val cancelledCopy = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val cancellingCapture = CountDownLatch(1)
        val releaseCapture = CountDownLatch(1)
        val screenshotCount = AtomicInteger()
        coEvery { displayRecorder.takeScreenshot() } answers {
            when (screenshotCount.incrementAndGet()) {
                1 -> savedCopy
                2 -> retainedCopy
                else -> {
                    cancellingCapture.countDown()
                    check(releaseCapture.await(5, TimeUnit.SECONDS))
                    cancelledCopy
                }
            }
        }
        val tempRoot = java.nio.file.Files.createTempDirectory("adv_live_save_no_recycle").toFile()
        val logDir = java.io.File(tempRoot, "log")

        try {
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
                    val saved = JSONObject(
                        bridge.saveFrameJson(JSONObject().put("path", "timeout_diag.png").toString()),
                    )
                    assertTrue(saved.getBoolean("ok"))
                    assertTrue(savedCopy.isRecycled)
                    assertFalse(sharedRecorderBitmap.isRecycled)

                    val cap = JSONObject(bridge.captureFrameJson())
                    assertTrue(cap.getBoolean("ok"))
                    val frameId = cap.getJSONObject("data").getString("frameId")
                    assertTrue(bridge.releaseFrame(frameId))
                    assertTrue(retainedCopy.isRecycled)

                    val cancelled = JSONObject(bridge.saveFrameJson("""{"path":"cancelled.png"}"""))
                    return PythonRunOutcome(status = cancelled.getString("status"))
                }

                override fun stopScript(runId: String, reason: String, interrupt: Boolean) = Unit
                override fun isInitialized(): Boolean = true
            }

            val engine = AdvancedEngine(
                ioDispatcher = Dispatchers.IO,
                displayConfigManager = displayConfigManager,
                displayRecorder = displayRecorder,
                actionExecutor = actionExecutor,
                pythonRuntime = fakeRuntime,
            )

            assertTrue(
                engine.start(
                    resultCode = Activity.RESULT_OK,
                    data = Intent(),
                    script = AdvancedScript(
                        id = "s-live-save",
                        name = "live_save",
                        source = "pass",
                        logDir = logDir,
                    ),
                    templateProvider = AdvancedTemplateProvider { null },
                    imageDetectorFactory = { detector },
                ),
            )
            assertTrue(cancellingCapture.await(5, TimeUnit.SECONDS))
            engine.stop()
            releaseCapture.countDown()
            assertTrue(engine.stopAndAwait(timeoutMs = 5_000))
            withTimeout(5_000L) {
                while (!engine.isQuiescent()) delay(10L)
            }
            assertTrue(engine.state.value is AdvancedExecutionState.Stopped)
            assertTrue(java.io.File(logDir, "frames/timeout_diag.png").isFile)
            assertFalse(java.io.File(logDir, "frames/cancelled.png").exists())
            assertTrue(cancelledCopy.isRecycled)
            assertFalse(sharedRecorderBitmap.isRecycled)
        } finally {
            releaseCapture.countDown()
            listOf(sharedRecorderBitmap, savedCopy, retainedCopy, cancelledCopy).forEach { bitmap ->
                if (!bitmap.isRecycled) bitmap.recycle()
            }
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `launchAppJson launches exported launcher activity on main and blocks late launch after stop`() = runBlocking {
        val displayConfigManager = createDisplayConfigManager()
        val displayRecorder = createDisplayRecorder()
        val actionExecutor = mockk<AndroidActionExecutor>(relaxed = true)
        val launchedIntents = mutableListOf<Pair<Thread, Intent>>()
        val mainLooperThread = android.os.Looper.getMainLooper().thread
        every { actionExecutor.startActivity(any()) } answers {
            launchedIntents.add(Thread.currentThread() to firstArg())
        }

        val pm = mockk<android.content.pm.PackageManager>()
        every {
            pm.resolveActivity(any<Intent>(), any<android.content.pm.PackageManager.ResolveInfoFlags>())
        } answers {
            val query = firstArg<Intent>()
            when (query.`package`) {
                "com.example.allowed" -> android.content.pm.ResolveInfo().apply {
                    activityInfo = android.content.pm.ActivityInfo().apply {
                        packageName = "com.example.allowed"
                        name = "com.example.allowed.MainActivity"
                        exported = true
                    }
                }
                "com.example.privateapp" -> android.content.pm.ResolveInfo().apply {
                    activityInfo = android.content.pm.ActivityInfo().apply {
                        packageName = "com.example.privateapp"
                        name = "com.example.privateapp.HiddenActivity"
                        exported = false
                    }
                }
                else -> null
            }
        }

        val detector = mockk<ImageDetector>(relaxed = true)
        val stopLatch = CountDownLatch(1)
        val stopReady = AtomicBoolean(false)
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
                val allowedRes = JSONObject(bridge.launchAppJson("com.example.allowed"))
                assertTrue(allowedRes.getBoolean("ok"))
                assertTrue(allowedRes.getJSONObject("data").getBoolean("completed"))

                val privateRes = JSONObject(bridge.launchAppJson("com.example.privateapp"))
                assertTrue(privateRes.getBoolean("ok"))
                assertFalse(privateRes.getJSONObject("data").getBoolean("completed"))

                val missingRes = JSONObject(bridge.launchAppJson("com.example.missing"))
                assertTrue(missingRes.getBoolean("ok"))
                assertFalse(missingRes.getJSONObject("data").getBoolean("completed"))

                val invalidRes = JSONObject(bridge.launchAppJson("not a valid package!"))
                assertFalse(invalidRes.getBoolean("ok"))
                assertEquals("invalid_argument", invalidRes.getString("code"))

                stopReady.set(true)
                stopLatch.await(3, TimeUnit.SECONDS)
                val lateLaunch = JSONObject(bridge.launchAppJson("com.example.allowed"))
                assertFalse(lateLaunch.getBoolean("ok"))
                assertEquals("stopped", lateLaunch.getString("status"))
                return PythonRunOutcome(status = "stopped", reason = "user_stop")
            }

            override fun stopScript(runId: String, reason: String, interrupt: Boolean) {
                stopLatch.countDown()
            }

            override fun isInitialized(): Boolean = true
        }

        val engine = AdvancedEngine(
            ioDispatcher = Dispatchers.IO,
            screenSource = DisplayRecorderFrameSource(displayConfigManager, displayRecorder),
            actionExecutor = actionExecutor,
            pythonRuntime = fakeRuntime,
            ocrModelsRepository = null,
            packageManager = pm,
        )

        assertTrue(
            engine.start(
                resultCode = Activity.RESULT_OK,
                data = Intent(),
                script = AdvancedScript(id = "s-launch", name = "launch_app", source = "pass"),
                templateProvider = AdvancedTemplateProvider { null },
                imageDetectorFactory = { detector },
            ),
        )
        withTimeout(5_000L) {
            while (!stopReady.get()) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                delay(10L)
            }
        }
        assertTrue(engine.stopAndAwait(AdvancedStopReason.USER_STOP, timeoutMs = 5_000L))

        assertEquals(1, launchedIntents.size)
        val (dispatchThread, intent) = launchedIntents.single()
        assertEquals(mainLooperThread, dispatchThread)
        assertEquals(Intent.ACTION_MAIN, intent.action)
        assertTrue(intent.hasCategory(Intent.CATEGORY_LAUNCHER))
        assertEquals("com.example.allowed", intent.component?.packageName)
        assertEquals("com.example.allowed.MainActivity", intent.component?.className)
        assertTrue((intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        verify(exactly = 1) { actionExecutor.startActivity(any()) }
    }
}
