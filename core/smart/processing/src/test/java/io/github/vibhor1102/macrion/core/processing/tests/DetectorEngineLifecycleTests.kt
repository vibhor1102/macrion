/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.processing.tests

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.content.res.Configuration
import android.graphics.Point
import android.os.Build

import androidx.test.ext.junit.runners.AndroidJUnit4

import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.OCRModelsRepository
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.domain.OCRModel
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.domain.OCRModelState
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.data.DetectorEngine
import io.github.vibhor1102.macrion.core.processing.data.DetectorState
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingListener
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.processing.domain.DebugReportTimingListener

import io.mockk.MockKAnnotations
import io.mockk.clearAllMocks
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.impl.annotations.RelaxedMockK
import io.mockk.mockk
import io.mockk.verify

import kotlinx.coroutines.channels.Channel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Verifies frame draining, capture resize, and detection startup and shutdown across display changes. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class DetectorEngineLifecycleTests {

    private companion object {
        private val TEST_DISPLAY_SIZE = Point(1080, 1920)
        private val TEST_DISPLAY_CONFIG = DisplayConfig(
            sizePx = TEST_DISPLAY_SIZE,
            orientation = Configuration.ORIENTATION_PORTRAIT,
            safeInsetTopPx = 0,
            roundedCorners = emptyMap(),
        )
        // Must match the private constants in DetectorEngine.
        private const val ORIENTATION_DEBOUNCE_MS = 100L
        private const val NO_IMAGE_DELAY_MS = 20L
        // Headroom: debounce fires at 100 ms, then the loop's current null-delay (≤ 20 ms)
        // must also expire before the loop sees the new geometry revision.
        private const val ADVANCE_MS = ORIENTATION_DEBOUNCE_MS + NO_IMAGE_DELAY_MS + 20L

        private val TEST_SCENARIO = Scenario(
            id = Identifier(databaseId = 1L),
            name = "Test Scenario",
            detectionQuality = 600,
        )
    }

    @RelaxedMockK private lateinit var mockDisplayConfigManager: DisplayConfigManager
    @RelaxedMockK private lateinit var mockBitmapRepository: BitmapRepository
    @RelaxedMockK private lateinit var mockScalingManager: ScalingManager
    @RelaxedMockK private lateinit var mockDisplayRecorder: DisplayRecorder
    @RelaxedMockK private lateinit var mockActionExecutor: AndroidActionExecutor
    @RelaxedMockK private lateinit var mockSettingsRepository: SettingsRepository
    @RelaxedMockK private lateinit var mockAppComponentsProvider: AppComponentsProvider
    @RelaxedMockK private lateinit var mockDebuggingListener: SmartProcessingListener
    @RelaxedMockK private lateinit var mockDebugReportTimingListener: DebugReportTimingListener
    @RelaxedMockK private lateinit var mockOcrModelsRepository: OCRModelsRepository
    @RelaxedMockK private lateinit var mockImageDetector: ImageDetector
    @RelaxedMockK private lateinit var mockContext: Context
    @RelaxedMockK private lateinit var mockIntent: Intent

    @Before
    fun setUp() {
        MockKAnnotations.init(this)

        every { mockDisplayConfigManager.displayConfig } returns TEST_DISPLAY_CONFIG
        every { mockScalingManager.startScaling(TEST_DISPLAY_SIZE, any(), any()) } returns TEST_DISPLAY_SIZE
        every { mockScalingManager.refreshScaling(TEST_DISPLAY_SIZE) } returns TEST_DISPLAY_SIZE
        coEvery { mockDisplayRecorder.startScreenRecord(any()) } returns true
        coEvery { mockDisplayRecorder.validateScreenCapture() } returns true
        every { mockDisplayRecorder.isCaptureGeometryReady() } returns true
        every { mockSettingsRepository.isInputBlockWorkaroundEnabled() } returns false
        every { mockAppComponentsProvider.originalAppId } returns "test.app"
        // Return null so the processing loop stays in the lightweight null-delay branch.
        // MockK handles suspend functions natively — no runBlocking wrapper per call,
        // so this is safe to call on every iteration of the infinite detection loop.
        coEvery { mockDisplayRecorder.acquireLatestBitmap() } returns null
    }

    @After
    fun tearDown() {
        clearAllMocks()
    }

    /**
     * Regression test for the original bug: actions were interrupted on rotation.
     *
     * Simulates a frame that is mid-execution when the orientation change fires: the loop is
     * suspended inside acquireLatestBitmap() waiting for a frame from the channel. The orientation
     * handler waits for the frame loop to finish.
     *
     * Verify that resizeDisplay is NOT called while the frame is in progress, and IS called only
     * after the frame is released and the loop exits cleanly.
     */
    @Test
    fun `in-progress frame completes before display is resized on orientation change`() = runTest {
        // Replace the null stub with a channel so we control exactly when each frame is delivered.
        val frameChannel = Channel<Bitmap?>(capacity = Channel.UNLIMITED)
        coEvery { mockDisplayRecorder.acquireLatestBitmap() } coAnswers { frameChannel.receive() }

        val (engine, orientationListener) = startDetectionAndCaptureOrientationListener()
        // Loop is now blocked in frameChannel.receive() — simulating a frame in progress.

        orientationListener(mockContext)
        // Advance past the debounce: the orientation handler enters join(),
        // but the processing loop is still suspended in frameChannel.receive() — join() waits.
        advanceTimeBy(ADVANCE_MS)

        // Display must NOT have been resized yet — the frame is still "in progress".
        verify(exactly = 0) { mockScalingManager.refreshScaling(TEST_DISPLAY_SIZE) }

        // Release the blocked frame. The loop resumes, returns null from acquireLatestBitmap(),
        // waits through the null-image delay, then sees the new revision and exits cleanly.
        frameChannel.send(null)
        advanceTimeBy(NO_IMAGE_DELAY_MS + 5)

        // Frame is done — resize must have happened now.
        verify(exactly = 1) { mockScalingManager.refreshScaling(TEST_DISPLAY_SIZE) }

        // The restarted loop is blocked in frameChannel.receive() again. Stop to let runTest clean up.
        stopDetection(engine)
    }

    /**
     * Verify that an orientation change during DETECTING calls refreshScaling and
     * onEventsProcessingCancelled, then resumes detection (state returns to DETECTING).
     */
    @Test
    fun `orientation change during detecting resumes detection after resize`() = runTest {
        val (engine, orientationListener) = startDetectionAndCaptureOrientationListener()

        orientationListener(mockContext)
        advanceTimeBy(ADVANCE_MS)

        verify(exactly = 1) { mockScalingManager.refreshScaling(TEST_DISPLAY_SIZE) }
        verify(exactly = 1) { mockDebuggingListener.onEventsProcessingCancelled() }
        assertEquals(DetectorState.DETECTING, engine.state.value)

        stopDetection(engine)
    }

    /**
     * Rapid orientation changes during DETECTING must be debounced to a single
     * refreshScaling call, matching the behaviour already verified for RECORDING state.
     */
    @Test
    fun `rapid orientation changes during detecting are debounced to a single resize`() = runTest {
        val (engine, orientationListener) = startDetectionAndCaptureOrientationListener()

        orientationListener(mockContext)
        orientationListener(mockContext)
        orientationListener(mockContext)
        advanceTimeBy(ADVANCE_MS)

        verify(exactly = 1) { mockScalingManager.refreshScaling(TEST_DISPLAY_SIZE) }

        stopDetection(engine)
    }

    @Test
    fun `failure from a superseded resize does not stop detection`() = runTest {
        val (engine, orientationListener) = startDetectionAndCaptureOrientationListener()
        val oldResizeStarted = CompletableDeferred<Unit>()
        val finishOldResize = CompletableDeferred<Unit>()
        var resizeAttempts = 0
        coEvery { mockDisplayRecorder.resizeDisplay(any(), any()) } coAnswers {
            resizeAttempts++
            if (resizeAttempts == 1) {
                oldResizeStarted.complete(Unit)
                withContext(NonCancellable) {
                    finishOldResize.await()
                    throw IllegalStateException("The old capture geometry is obsolete")
                }
            }
        }

        orientationListener(mockContext)
        advanceTimeBy(ADVANCE_MS)
        assertTrue(oldResizeStarted.isCompleted)

        orientationListener(mockContext)
        finishOldResize.complete(Unit)
        advanceTimeBy(ADVANCE_MS)

        assertEquals(2, resizeAttempts)
        assertEquals(DetectorState.DETECTING, engine.state.value)
        stopDetection(engine)
    }

    @Test
    fun `successive orientation changes each trigger a resize`() = runTest {
        val (engine, orientationListener) = startDetectionAndCaptureOrientationListener()

        orientationListener(mockContext)
        advanceTimeBy(ADVANCE_MS)

        orientationListener(mockContext)
        advanceTimeBy(ADVANCE_MS)

        verify(exactly = 2) { mockScalingManager.refreshScaling(TEST_DISPLAY_SIZE) }

        stopDetection(engine)
    }

    @Test
    fun `pausing clears bitmap cache after restoring recorder size`() = runTest {
        val (engine, _) = startDetectionAndCaptureOrientationListener()

        stopDetection(engine)

        // Detection start clears stale entries once; settled pause clears the bitmaps loaded by that run.
        verify(exactly = 2) { mockBitmapRepository.clearCache() }
        coVerifyOrder {
            mockScalingManager.stopScaling()
            mockDisplayRecorder.resizeDisplay(TEST_DISPLAY_CONFIG)
            mockBitmapRepository.clearCache()
        }
    }

    @Test
    fun `immediate pause during detector setup releases resources and returns to recording`() = runTest {
        val (engine, _) = startDetectionAndCaptureOrientationListener(advanceToDetecting = false)
        assertEquals(DetectorState.STARTING_DETECTION, engine.state.value)

        engine.stopDetection()
        assertEquals(DetectorState.STOPPING_DETECTION, engine.state.value)
        advanceTimeBy(1)

        assertEquals(DetectorState.RECORDING, engine.state.value)
        verify(exactly = 1) { mockImageDetector.close() }
    }

    @Test
    fun `a failed OCR load cannot overwrite a pending pause`() = runTest {
        val (engine, _) = startRecordingAndCaptureOrientationListener()
        val event = ocrEventWithInstalledModels()
        every { mockImageDetector.loadTextDetectionModels(any(), any()) } answers {
            engine.stopDetection()
            false
        }

        assertTrue(startDetection(engine, listOf(event)))
        advanceTimeBy(1)

        verify(exactly = 1) { mockImageDetector.close() }
        coVerify(exactly = 0) { mockDisplayRecorder.acquireLatestBitmap() }
        assertEquals(DetectorState.RECORDING, engine.state.value)
    }

    @Test
    fun `a failed OCR load without a pause still publishes its error`() = runTest {
        val (engine, _) = startRecordingAndCaptureOrientationListener()
        val event = ocrEventWithInstalledModels()
        every { mockImageDetector.loadTextDetectionModels(any(), any()) } returns false

        assertTrue(startDetection(engine, listOf(event)))
        advanceTimeBy(1)

        assertEquals(DetectorState.ERROR_OCR_MODEL_NOT_FOUND, engine.state.value)
        engine.stopScreenRecord()
        advanceTimeBy(1)
        verify(exactly = 1) { mockImageDetector.close() }
        assertEquals(DetectorState.CREATED, engine.state.value)
    }

    private fun ocrEventWithInstalledModels(): ScreenEvent {
        coEvery { mockOcrModelsRepository.getDetectionModel() } returns
            OCRModel.Detection(OCRModelState.Installed("/detect"))
        coEvery { mockOcrModelsRepository.getRecognitionModelPath(OCRAlphabet.LATIN) } returns "/latin"
        return mockk { every { conditions } returns listOf(mockk<ScreenCondition.Number>()) }
    }

    @Test
    fun `pause cancels pending processing before asynchronous cleanup runs`() = runTest {
        var processingContext: kotlin.coroutines.CoroutineContext? = null
        coEvery { mockDisplayRecorder.acquireLatestBitmap() } coAnswers {
            processingContext = currentCoroutineContext()
            awaitCancellation()
        }
        val (engine, _) = startDetectionAndCaptureOrientationListener()

        engine.stopDetection()

        assertFalse("Pending gesture waits must be cancelled synchronously", processingContext!!.isActive)
        advanceTimeBy(1)
        assertEquals(DetectorState.RECORDING, engine.state.value)
    }

    @Test
    fun `geometry change during detector setup is applied before frame reads`() = runTest {
        val finishSetupResize = CompletableDeferred<Unit>()
        var resizeCount = 0
        coEvery { mockDisplayRecorder.resizeDisplay(TEST_DISPLAY_CONFIG, TEST_DISPLAY_SIZE) } coAnswers {
            if (++resizeCount == 1) finishSetupResize.await()
        }
        val (engine, geometryListener) = startDetectionAndCaptureOrientationListener(advanceToDetecting = false)

        geometryListener(mockContext)
        advanceTimeBy(ADVANCE_MS)
        assertEquals(DetectorState.STARTING_DETECTION, engine.state.value)
        verify(exactly = 0) { mockScalingManager.refreshScaling(TEST_DISPLAY_SIZE) }

        finishSetupResize.complete(Unit)
        advanceTimeBy(ADVANCE_MS)
        verify(exactly = 1) { mockScalingManager.refreshScaling(TEST_DISPLAY_SIZE) }
        coVerifyOrder {
            mockScalingManager.refreshScaling(TEST_DISPLAY_SIZE)
            mockDisplayRecorder.resizeDisplay(TEST_DISPLAY_CONFIG, TEST_DISPLAY_SIZE)
            mockDisplayRecorder.acquireLatestBitmap()
        }
        stopDetection(engine)
    }

    @Test
    fun `starting during an idle resize produces only one frame loop`() = runTest {
        val pausedResizeStarted = CompletableDeferred<Unit>()
        val finishPausedResize = CompletableDeferred<Unit>()
        var resizeCount = 0
        coEvery { mockDisplayRecorder.resizeDisplay(TEST_DISPLAY_CONFIG, TEST_DISPLAY_SIZE) } coAnswers {
            if (++resizeCount == 1) {
                pausedResizeStarted.complete(Unit)
                finishPausedResize.await()
            }
        }
        coEvery { mockDisplayRecorder.acquireLatestBitmap() } coAnswers { awaitCancellation() }
        val (engine, geometryListener) = startRecordingAndCaptureOrientationListener()

        try {
            geometryListener(mockContext)
            advanceTimeBy(ADVANCE_MS)
            assertTrue(pausedResizeStarted.isCompleted)
            assertTrue(startDetection(engine))
            advanceTimeBy(1)
            assertEquals(DetectorState.DETECTING, engine.state.value)
            coVerify(exactly = 0) { mockDisplayRecorder.acquireLatestBitmap() }

            finishPausedResize.complete(Unit)
            advanceTimeBy(ADVANCE_MS)
            coVerify(exactly = 1) { mockDisplayRecorder.acquireLatestBitmap() }
        } finally {
            finishPausedResize.complete(Unit)
            engine.stopScreenRecord()
            advanceTimeBy(1)
        }
    }

    @Test
    fun `projection stop interrupts startup and releases the partially opened capture`() = runTest {
        var validationCancelled = false
        coEvery { mockDisplayRecorder.validateScreenCapture() } coAnswers {
            try {
                awaitCancellation()
            } finally {
                validationCancelled = true
            }
        }
        val (engine, _) = startRecordingAndCaptureOrientationListener()
        coVerify(exactly = 1) { mockDisplayRecorder.validateScreenCapture() }
        assertEquals(DetectorState.TRANSITIONING, engine.state.value)

        engine.stopScreenRecord()
        advanceTimeBy(1)

        assertTrue(validationCancelled)
        coVerify(exactly = 1) { mockDisplayRecorder.stopProjection() }
        assertEquals(DetectorState.CREATED, engine.state.value)

        coEvery { mockDisplayRecorder.validateScreenCapture() } returns true
        engine.startScreenRecord(0, mockIntent)
        advanceTimeBy(1)
        assertEquals(DetectorState.RECORDING, engine.state.value)
        engine.stopScreenRecord()
        advanceTimeBy(1)
    }

    @Test
    fun `projection stop waits for cleanup already requested by pause`() = runTest {
        val (engine, _) = startDetectionAndCaptureOrientationListener()
        clearMocks(mockDisplayRecorder, answers = false)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            engine.state.collect { state ->
                if (state == DetectorState.STOPPING_DETECTION) engine.stopScreenRecord()
            }
        }

        engine.stopDetection()
        advanceTimeBy(1)

        coVerify(exactly = 0) { mockDisplayRecorder.resizeDisplay(any(), any()) }
        coVerify(exactly = 1) { mockDisplayRecorder.stopProjection() }
        assertEquals(DetectorState.CREATED, engine.state.value)
    }

    @Test
    fun `failed resize after pause releases the unusable projection`() = runTest {
        val (engine, _) = startDetectionAndCaptureOrientationListener()
        coEvery { mockDisplayRecorder.resizeDisplay(TEST_DISPLAY_CONFIG, TEST_DISPLAY_SIZE) } throws
            IllegalStateException("Virtual display already gone")

        engine.stopDetection()
        advanceTimeBy(1)

        assertEquals(DetectorState.CREATED, engine.state.value)
        coVerifyOrder {
            mockDisplayRecorder.resizeDisplay(TEST_DISPLAY_CONFIG, TEST_DISPLAY_SIZE)
            mockDisplayRecorder.stopProjection()
        }
    }

    @Test
    fun `projection stop observing setup releases the reserved detector`() = runTest {
        val (engine, _) = startDetectionAndCaptureOrientationListener(
            advanceToDetecting = false,
            beforeDetectionStarts = { detectorEngine ->
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    detectorEngine.state.collect { state ->
                        if (state == DetectorState.STARTING_DETECTION) detectorEngine.stopScreenRecord()
                    }
                }
            },
        )
        advanceTimeBy(1)

        verify(exactly = 0) { mockImageDetector.init() }
        verify(exactly = 1) { mockImageDetector.close() }
        assertEquals(DetectorState.CREATED, engine.state.value)
    }

    // ---- helpers ----

    private fun TestScope.startDetectionAndCaptureOrientationListener(
        advanceToDetecting: Boolean = true,
        beforeDetectionStarts: (DetectorEngine) -> Unit = {},
    ): Pair<DetectorEngine, (Context) -> Unit> {
        val (engine, geometryListener) = startRecordingAndCaptureOrientationListener()
        beforeDetectionStarts(engine)
        check(startDetection(engine))
        // 1 ms: runs startDetection setup (no internal delays), enters processScreenImages,
        // emits DETECTING, then suspends on the first null-image delay.
        if (advanceToDetecting) {
            advanceTimeBy(1)
            check(engine.state.value == DetectorState.DETECTING) {
                "Expected DETECTING after startDetection, got ${engine.state.value}"
            }
        }

        return engine to geometryListener
    }

    private fun TestScope.startRecordingAndCaptureOrientationListener(): Pair<DetectorEngine, (Context) -> Unit> {
        val engine = DetectorEngine(
            ioDispatcher = StandardTestDispatcher(testScheduler),
            displayConfigManager = mockDisplayConfigManager,
            bitmapRepository = mockBitmapRepository,
            scalingManager = mockScalingManager,
            displayRecorder = mockDisplayRecorder,
            actionExecutor = mockActionExecutor,
            settingsRepository = mockSettingsRepository,
            appComponentsProvider = mockAppComponentsProvider,
            debuggingListener = mockDebuggingListener,
            debugReportTimingListener = mockDebugReportTimingListener,
            ocrModelsRepository = mockOcrModelsRepository,
        )

        var capturedListener: ((Context) -> Unit)? = null
        every { mockDisplayConfigManager.addDisplayGeometryListener(any()) } answers {
            capturedListener = firstArg()
        }

        engine.startScreenRecord(0, mockIntent)
        // 1 ms: enough to run the startScreenRecord coroutine (no internal delays),
        // reaching state = RECORDING without advancing any detection-loop delays.
        advanceTimeBy(1)

        return engine to checkNotNull(capturedListener) { "Orientation listener was not registered" }
    }

    private fun startDetection(engine: DetectorEngine, screenEvents: List<ScreenEvent> = emptyList()): Boolean =
        engine.startDetection(
            context = mockContext,
            scenario = TEST_SCENARIO,
            screenEvents = screenEvents,
            triggerEvents = emptyList(),
            counters = emptyList(),
            liveDebugging = false,
            generateReport = false,
            imageDetectorFactory = { mockImageDetector },
        )

    /**
     * Cancels the active detection so the infinite processing loop is gone before runTest's
     * implicit advanceUntilIdle() cleanup runs. Without this, the loop keeps scheduling more
     * null-image delays and advanceUntilIdle() never terminates (causing OOM or a hang).
     */
    private fun TestScope.stopDetection(engine: DetectorEngine) {
        engine.stopDetection()
        // A single tick is enough: stopDetection launches a coroutine that immediately
        // calls cancelAndJoin() on the processing job (no internal delays), after which
        // the loop is gone and advanceUntilIdle() will terminate cleanly.
        advanceTimeBy(1)
    }
}
