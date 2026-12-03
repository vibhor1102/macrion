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
import android.content.res.Configuration
import android.graphics.Point
import android.os.Build
import android.view.Surface

import androidx.test.ext.junit.runners.AndroidJUnit4

import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.OCRModelsRepository
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.processing.data.DetectorEngine
import io.github.vibhor1102.macrion.core.processing.data.DetectorState
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingListener
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.processing.domain.DebugReportTimingListener

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.MockitoAnnotations
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.stub
import org.mockito.kotlin.whenever
import org.robolectric.annotation.Config

import org.mockito.Mockito.`when` as mockWhen

/**
 * Regression tests for the ConcurrentModificationException caused by rapid orientation changes
 * launching multiple coroutines on processingScope that concurrently accessed ScalingManager.
 *
 * Fixed by: limitedParallelism(1) on processingScope + debouncing in onScreenOrientationChanged.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class DetectorEngineOrientationTests {

    private companion object {
        private val TEST_DISPLAY_SIZE = Point(1080, 1920)
        private val TEST_DISPLAY_CONFIG = DisplayConfig(
            sizePx = TEST_DISPLAY_SIZE,
            orientation = Configuration.ORIENTATION_PORTRAIT,
            safeInsetTopPx = 0,
            roundedCorners = emptyMap(),
        )
        private const val ORIENTATION_DEBOUNCE_MS = 100L
    }

    @Mock private lateinit var mockDisplayConfigManager: DisplayConfigManager
    @Mock private lateinit var mockBitmapRepository: BitmapRepository
    @Mock private lateinit var mockScalingManager: ScalingManager
    @Mock private lateinit var mockDisplayRecorder: DisplayRecorder
    @Mock private lateinit var mockActionExecutor: AndroidActionExecutor
    @Mock private lateinit var mockSettingsRepository: SettingsRepository
    @Mock private lateinit var mockAppComponentsProvider: AppComponentsProvider
    @Mock private lateinit var mockDebuggingListener: SmartProcessingListener
    @Mock private lateinit var mockDebugReportTimingListener: DebugReportTimingListener
    @Mock private lateinit var mockOcrModelsRepository: OCRModelsRepository

    private val mockContext: Context = mock(Context::class.java)
    private val mockIntent: Intent = mock(Intent::class.java)

    @Before
    fun setUp() {
        MockitoAnnotations.openMocks(this)
        mockDisplayRecorder.stub {
            on { startScreenRecord(TEST_DISPLAY_CONFIG) } doReturn true
            on { validateScreenCapture() } doReturn true
        }
        mockWhen(mockDisplayConfigManager.displayConfig).thenReturn(TEST_DISPLAY_CONFIG)
    }

    /**
     * Regression test: before the fix, two concurrent orientation-change coroutines would race on
     * ScalingManager's internal map, causing a ConcurrentModificationException. Verify that N rapid
     * orientation changes result in exactly one refreshScaling/resizeDisplay call.
     */
    @Test
    fun `rapid orientation changes are debounced to a single resize call`() = runTest {
        val orientationListener = startRecordingAndCaptureOrientationListener()

        // Simulate 3 rapid orientation changes (e.g. device tumbling during rotation)
        orientationListener(mockContext)
        orientationListener(mockContext)
        orientationListener(mockContext)

        // Let the debounce settle — advanceUntilIdle advances virtual time past the delay
        advanceUntilIdle()

        // Only one resize should occur despite 3 orientation events
        verify(mockScalingManager, times(1)).refreshScaling(TEST_DISPLAY_SIZE)
    }

    @Test
    fun resizeUsesThePhysicalDisplaySnapshotThatWasScaled() = runTest {
        val engine = newEngine()
        val orientationListener = startRecordingAndCaptureOrientationListener(engine)
        val scaledSize = Point(540, 960)
        val rotated = TEST_DISPLAY_CONFIG.copy(
            sizePx = Point(1920, 1080),
            orientation = Configuration.ORIENTATION_LANDSCAPE,
            rotation = Surface.ROTATION_90,
        )
        mockWhen(mockScalingManager.refreshScaling(TEST_DISPLAY_SIZE)).thenAnswer {
            mockWhen(mockDisplayConfigManager.displayConfig).thenReturn(rotated)
            scaledSize
        }

        orientationListener(mockContext)
        advanceUntilIdle()

        verify(mockDisplayRecorder).resizeDisplay(TEST_DISPLAY_CONFIG, scaledSize)
        engine.stopScreenRecord()
        advanceUntilIdle()
    }

    /**
     * Verify that a new orientation event within the debounce window resets the timer, so the
     * resize is delayed until the window has been quiet for the full debounce duration.
     */
    @Test
    fun `orientation change within debounce window resets the timer`() = runTest {
        val orientationListener = startRecordingAndCaptureOrientationListener()

        // First orientation event
        orientationListener(mockContext)

        // Advance almost to the debounce deadline (does NOT call advanceUntilIdle — that would
        // advance time further and prematurely trigger the delay)
        advanceTimeBy(ORIENTATION_DEBOUNCE_MS - 1)

        // Second event fires just before the first would settle — resets the debounce timer
        orientationListener(mockContext)

        // The original deadline has now passed, but the second event's window has not
        advanceTimeBy(1)
        verify(mockScalingManager, never()).refreshScaling(TEST_DISPLAY_SIZE)

        // Only after the second event's full debounce window expires does the resize happen
        advanceUntilIdle()
        verify(mockScalingManager, times(1)).refreshScaling(TEST_DISPLAY_SIZE)
    }

    @Test
    fun `capture stays active while mismatched dimensions settle after an app rotates`() = runTest {
        val orientationListener = startRecordingAndCaptureOrientationListener()
        mockWhen(mockDisplayRecorder.isCaptureAreaIncompatible()).thenReturn(true)
        orientationListener(mockContext)

        // The Android 14 device took over 500 ms to publish matching display metrics.
        advanceTimeBy(550)
        verify(mockDisplayRecorder, never()).stopProjection()

        mockWhen(mockDisplayRecorder.isCaptureAreaIncompatible()).thenReturn(false)
        orientationListener(mockContext)
        advanceUntilIdle()

        verify(mockDisplayRecorder, never()).stopProjection()
        verify(mockScalingManager, times(1)).refreshScaling(TEST_DISPLAY_SIZE)
    }

    @Test
    fun `a persistent partial capture still stops the projection`() = runTest {
        val orientationListener = startRecordingAndCaptureOrientationListener()
        mockWhen(mockDisplayRecorder.isCaptureAreaIncompatible()).thenReturn(true)
        orientationListener(mockContext)

        advanceUntilIdle()

        verify(mockDisplayRecorder, times(1)).stopProjection()
        verify(mockScalingManager, never()).refreshScaling(TEST_DISPLAY_SIZE)
    }

    @Test
    fun `a stop callback during the transition shares the pending cleanup`() = runTest {
        val engine = newEngine()
        engine.startScreenRecord(0, mockIntent)
        advanceUntilIdle()
        assertEquals(DetectorState.RECORDING, engine.state.value)

        var repeatedStop = false
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            engine.state.collect { state ->
                if (state == DetectorState.TRANSITIONING) {
                    repeatedStop = true
                    engine.stopScreenRecord()
                }
            }
        }

        val finishCleanup = CompletableDeferred<Unit>()
        whenever(mockDisplayRecorder.stopProjection()).doSuspendableAnswer { finishCleanup.await() }

        engine.stopScreenRecord()
        runCurrent()

        assertTrue(repeatedStop)
        verify(mockDisplayRecorder, times(1)).stopProjection()
        finishCleanup.complete(Unit)
        advanceUntilIdle()
        assertEquals(DetectorState.CREATED, engine.state.value)
    }

    @Test
    fun `failed capture startup releases projection and allows another request`() = runTest {
        val engine = newEngine()
        whenever(mockDisplayRecorder.startScreenRecord(TEST_DISPLAY_CONFIG))
            .thenThrow(IllegalStateException("Virtual display unavailable"))
            .thenReturn(false, true)

        repeat(2) {
            engine.startScreenRecord(0, mockIntent)
            advanceUntilIdle()
            assertEquals(DetectorState.CREATED, engine.state.value)
        }
        verify(mockDisplayRecorder, times(2)).stopProjection()
        verify(mockDisplayRecorder, never()).validateScreenCapture()

        engine.startScreenRecord(0, mockIntent)
        advanceUntilIdle()
        assertEquals(DetectorState.RECORDING, engine.state.value)
        engine.stopScreenRecord()
        advanceUntilIdle()
    }

    @Test
    fun `failed geometry update releases projection and allows another request`() = runTest {
        val engine = newEngine()
        whenever(mockDisplayRecorder.resizeDisplay(TEST_DISPLAY_CONFIG, TEST_DISPLAY_SIZE))
            .thenThrow(IllegalStateException("Virtual display unavailable"))
        val orientationListener = startRecordingAndCaptureOrientationListener(engine)

        orientationListener(mockContext)
        advanceUntilIdle()

        verify(mockDisplayRecorder).stopProjection()
        assertEquals(DetectorState.CREATED, engine.state.value)

        engine.startScreenRecord(0, mockIntent)
        advanceUntilIdle()
        assertEquals(DetectorState.RECORDING, engine.state.value)
        engine.stopScreenRecord()
        advanceUntilIdle()
    }

    @Test
    fun `projection teardown failure does not block a new capture`() = runTest {
        val engine = newEngine()
        whenever(mockDisplayRecorder.stopProjection())
            .thenThrow(IllegalStateException("Projection already gone"))
            .thenReturn(Unit)
        engine.startScreenRecord(0, mockIntent)
        advanceUntilIdle()
        assertEquals(DetectorState.RECORDING, engine.state.value)

        engine.stopScreenRecord()
        advanceUntilIdle()
        assertEquals(DetectorState.CREATED, engine.state.value)

        engine.startScreenRecord(0, mockIntent)
        advanceUntilIdle()
        assertEquals(DetectorState.RECORDING, engine.state.value)
        engine.stopScreenRecord()
        advanceUntilIdle()
    }

    private fun TestScope.newEngine(): DetectorEngine =
        DetectorEngine(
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

    private fun TestScope.startRecordingAndCaptureOrientationListener(engine: DetectorEngine = newEngine()): (Context) -> Unit {
        mockWhen(mockScalingManager.refreshScaling(TEST_DISPLAY_SIZE)).thenReturn(TEST_DISPLAY_SIZE)

        engine.startScreenRecord(0, mockIntent)

        // The orientation listener is registered synchronously before the coroutine launch
        val listenerCaptor = argumentCaptor<(Context) -> Unit>()
        verify(mockDisplayConfigManager).addDisplayGeometryListener(listenerCaptor.capture())

        advanceUntilIdle() // Complete startProjection + startScreenRecord → state = RECORDING

        return listenerCaptor.firstValue
    }
}
