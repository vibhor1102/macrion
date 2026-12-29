/*
 * Copyright (C) 2023 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.display

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.view.Surface

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.display.recorder.ImageReaderProxy
import io.github.vibhor1102.macrion.core.display.recorder.MediaProjectionProxy
import io.github.vibhor1102.macrion.core.display.recorder.VIRTUAL_DISPLAY_NAME

import io.github.vibhor1102.macrion.core.display.shadows.ShadowImageReader
import io.github.vibhor1102.macrion.core.display.utils.anyNotNull

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.nullable
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doThrow
import org.mockito.Mock
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when` as mockWhen
import org.mockito.MockitoAnnotations

import org.robolectric.annotation.Config

/** Test the [DisplayRecorder] class. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q], shadows = [ ShadowImageReader::class ])
class DisplayRecorderTests {

    private companion object {
        private const val TEST_DATA_RESULT_CODE = 42
        private val TEST_DATA_PROJECTION_DATA_INTENT = Intent()

        private const val TEST_DATA_DENSITY_DPI = 180
        private val TEST_DATA_CONFIGURATION = Configuration().apply { densityDpi = TEST_DATA_DENSITY_DPI }

        private const val TEST_DATA_DISPLAY_SIZE_WIDTH = 800
        private const val TEST_DATA_DISPLAY_SIZE_HEIGHT = 600
        private val TEST_DATA_DISPLAY_SIZE = Point(TEST_DATA_DISPLAY_SIZE_WIDTH, TEST_DATA_DISPLAY_SIZE_HEIGHT)
        private val TEST_DISPLAY_CONFIG = DisplayConfig(
            sizePx = TEST_DATA_DISPLAY_SIZE,
            orientation = Configuration.ORIENTATION_LANDSCAPE,
            safeInsetTopPx = 0,
            roundedCorners = emptyMap(),
        )
    }

    /** Interface to be mocked in order to verify the calls to the stop listener. */
    interface StoppedListener {
        fun onStopped()
    }

    @Mock private lateinit var mockContext: Context
    @Mock private lateinit var mockResources: Resources
    @Mock private lateinit var mockMediaProjectionManager: MediaProjectionManager
    @Mock private lateinit var mockMediaProjection: MediaProjection
    @Mock private lateinit var mockImageReader: ImageReader
    @Mock private lateinit var mockScreenImage: Image
    @Mock private lateinit var mockSurface: Surface
    @Mock private lateinit var mockVirtualDisplay: VirtualDisplay
    @Mock private lateinit var mockStoppedListener: StoppedListener
    @Mock private lateinit var mockBitmapRepository: BitmapRepository
    @Mock private lateinit var mockDisplayConfigManager: DisplayConfigManager

    /** The object under tests. */
    private lateinit var displayRecorder: DisplayRecorder

    @Before
    fun setUp() {
        MockitoAnnotations.openMocks(this)

        // Setup context mocks and display metrics
        mockWhen(mockContext.getSystemService(Context.MEDIA_PROJECTION_SERVICE)).thenReturn(mockMediaProjectionManager)
        mockWhen(mockContext.resources).thenReturn(mockResources)
        mockWhen(mockResources.configuration).thenReturn(TEST_DATA_CONFIGURATION)

        // Setup Image reader
        ShadowImageReader.setMockInstance(mockImageReader)
        mockWhen(mockImageReader.surface).thenReturn(mockSurface)
        mockWhen(mockImageReader.acquireLatestImage()).thenReturn(mockScreenImage)

        // Setup projection mocks
        mockWhen(mockMediaProjectionManager.getMediaProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT))
            .thenReturn(mockMediaProjection)
        mockWhen(mockMediaProjection.createVirtualDisplay(
            VIRTUAL_DISPLAY_NAME,
            TEST_DATA_DISPLAY_SIZE_WIDTH,
            TEST_DATA_DISPLAY_SIZE_HEIGHT,
            TEST_DATA_DENSITY_DPI,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            mockSurface,
            null,
            null)
        ).thenReturn(mockVirtualDisplay)

        mockWhen(mockDisplayConfigManager.displayConfig).thenReturn(TEST_DISPLAY_CONFIG)
        mockWhen(mockDisplayConfigManager.isDisplayRotationCurrent()).thenReturn(true)
        displayRecorder = DisplayRecorder(
            mockContext,
            MediaProjectionProxy(),
            ImageReaderProxy(mockBitmapRepository),
            mockDisplayConfigManager,
        )
    }

    @After
    fun tearDown() {
        ShadowImageReader.reset()
    }

    @Test
    fun startProjection() = runBlocking {
        displayRecorder.startProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT,
            mockStoppedListener::onStopped)

        verify(mockMediaProjection).registerCallback(anyNotNull(), anyNotNull())
    }

    @Test
    fun startProjection_alreadyStarted() = runBlocking {
        displayRecorder.startProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT,
            mockStoppedListener::onStopped)
        displayRecorder.startProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT,
            mockStoppedListener::onStopped)

        verify(mockMediaProjection, times(1)).registerCallback(anyNotNull(), anyNotNull())
    }

    @Test
    fun newProjectionStartsWithoutDelayAfterPreviousRequestRetried() = runTest {
        mockWhen(mockMediaProjectionManager.getMediaProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT))
            .thenThrow(SecurityException("Foreground service not ready"))
            .thenReturn(mockMediaProjection)

        displayRecorder.startProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT,
            mockStoppedListener::onStopped)
        val timeAfterRetry = testScheduler.currentTime
        assertTrue(timeAfterRetry > 0)
        displayRecorder.stopProjection()

        displayRecorder.startProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT,
            mockStoppedListener::onStopped)
        assertEquals(timeAfterRetry, testScheduler.currentTime)
        verify(mockMediaProjection, times(2)).registerCallback(anyNotNull(), anyNotNull())
    }

    @Test
    fun startScreenRecord() = runBlocking {
        displayRecorder.startProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT,
            mockStoppedListener::onStopped)
        assertTrue(displayRecorder.startScreenRecord(TEST_DISPLAY_CONFIG))

        assertEquals(1, ShadowImageReader.getInstanceCreationCount())
    }

    @Test
    fun startScreenRecordReportsMissingVirtualDisplay() = runBlocking {
        mockWhen(mockMediaProjection.createVirtualDisplay(
            VIRTUAL_DISPLAY_NAME,
            TEST_DATA_DISPLAY_SIZE_WIDTH,
            TEST_DATA_DISPLAY_SIZE_HEIGHT,
            TEST_DATA_DENSITY_DPI,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            mockSurface,
            null,
            null,
        )).thenReturn(null)
        displayRecorder.startProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT,
            mockStoppedListener::onStopped)

        assertFalse(displayRecorder.startScreenRecord(TEST_DISPLAY_CONFIG))
        verify(mockImageReader).close()
    }

    @Test
    fun startScreenRecord_alreadyStarted() = runBlocking  {
        displayRecorder.startProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT,
            mockStoppedListener::onStopped)
        displayRecorder.startScreenRecord(TEST_DISPLAY_CONFIG)
        displayRecorder.startScreenRecord(TEST_DISPLAY_CONFIG)

        assertEquals(1, ShadowImageReader.getInstanceCreationCount())
    }

    @Test
    fun stopProjection() = runBlocking {
        displayRecorder.startProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT,
            mockStoppedListener::onStopped)
        displayRecorder.startScreenRecord(TEST_DISPLAY_CONFIG)

        displayRecorder.stopProjection()

        inOrder(mockVirtualDisplay, mockImageReader, mockMediaProjection).apply {
            verify(mockVirtualDisplay).release()
            verify(mockImageReader).close()
            verify(mockMediaProjection).unregisterCallback(anyNotNull())
            verify(mockMediaProjection).stop()
        }
        Unit
    }

    @Test
    fun releaseFailureStillClosesReaderAndStopsProjection() = runBlocking {
        displayRecorder.startProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT,
            mockStoppedListener::onStopped)
        displayRecorder.startScreenRecord(TEST_DISPLAY_CONFIG)
        doThrow(IllegalStateException("Virtual display already gone")).`when`(mockVirtualDisplay).release()

        val failure = runCatching { displayRecorder.stopProjection() }.exceptionOrNull()
        assertEquals("Virtual display already gone", failure?.message)
        verify(mockImageReader).close()
        verify(mockMediaProjection).stop()
    }

    @Test
    fun screenshotPixelsAreIndependentOfTheReusedFrame() = runBlocking {
        val imageReader = mock(ImageReaderProxy::class.java)
        mockWhen(imageReader.surface).thenReturn(mockSurface)
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.RED)
        mockWhen(imageReader.getLastFrameForScreenshot()).thenReturn(bitmap)
        val recorder = DisplayRecorder(mockContext, MediaProjectionProxy(), imageReader, mockDisplayConfigManager)
        recorder.startProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT, mockStoppedListener::onStopped)
        recorder.startScreenRecord(TEST_DISPLAY_CONFIG)

        val screenshot = requireNotNull(recorder.takeScreenshot())
        bitmap.eraseColor(Color.BLUE)

        assertNotSame(bitmap, screenshot)
        assertEquals(Color.RED, screenshot.getPixel(0, 0))
    }

    @Test
    fun screenshotWaitsWhenDisplayRotationChangesBeforeMetrics() = runTest {
        val imageReader = mock(ImageReaderProxy::class.java)
        mockWhen(imageReader.surface).thenReturn(mockSurface)
        val recorder = DisplayRecorder(mockContext, MediaProjectionProxy(), imageReader, mockDisplayConfigManager)
        recorder.startProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT, mockStoppedListener::onStopped)
        recorder.startScreenRecord(TEST_DISPLAY_CONFIG)
        mockWhen(mockDisplayConfigManager.isDisplayRotationCurrent()).thenReturn(false)

        assertEquals(null, recorder.takeScreenshot())

        verify(imageReader, never()).getLastFrameForScreenshot()
        assertEquals(2_000L, testScheduler.currentTime)
    }

    @Test
    fun screenshotDiscardsTheCopyIfRotationChangesDuringCapture() = runTest {
        val (recorder, source, copy) = screenshotWithControlledCopy()
        mockWhen(source.copy(Bitmap.Config.ARGB_8888, false)).thenAnswer {
            mockWhen(mockDisplayConfigManager.isDisplayRotationCurrent()).thenReturn(false)
            copy
        }

        assertEquals(null, recorder.takeScreenshot())
        assertTrue(copy.isRecycled)
    }

    @Test
    fun cancellingCaptureWhileCopyingReleasesTheBitmap() = runTest {
        val (recorder, source, copy) = screenshotWithControlledCopy()
        val screenshot = launch(start = CoroutineStart.LAZY) { recorder.takeScreenshot() }
        mockWhen(source.copy(Bitmap.Config.ARGB_8888, false)).thenAnswer {
            screenshot.cancel()
            copy
        }

        screenshot.join()

        assertTrue(screenshot.isCancelled)
        assertTrue(copy.isRecycled)
    }

    private suspend fun screenshotWithControlledCopy(): Triple<DisplayRecorder, Bitmap, Bitmap> {
        val imageReader = mock(ImageReaderProxy::class.java)
        mockWhen(imageReader.surface).thenReturn(mockSurface)
        val source = mock(Bitmap::class.java)
        val copy = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        mockWhen(imageReader.getLastFrameForScreenshot()).thenReturn(source)
        val recorder = DisplayRecorder(mockContext, MediaProjectionProxy(), imageReader, mockDisplayConfigManager)
        recorder.startProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT, mockStoppedListener::onStopped)
        recorder.startScreenRecord(TEST_DISPLAY_CONFIG)
        return Triple(recorder, source, copy)
    }

    @Test
    fun screenshotTimesOutWhenNoFrameArrives() = runTest {
        assertEquals(null, displayRecorder.takeScreenshot())
        assertEquals(2_000L, testScheduler.currentTime)
    }

    @Test
    fun aTemporarilyEmptyFrameQueueDoesNotRejectCaptureSupport() = runTest {
        assertTrue(displayRecorder.validateScreenCapture())
        assertEquals(2_000L, testScheduler.currentTime)
    }

    @Test
    fun stopProjection_notStarted() = runBlocking {
        displayRecorder.stopProjection()

        verify(mockVirtualDisplay, never()).release()
        verify(mockImageReader, never()).setOnImageAvailableListener(null, null)
        verify(mockImageReader, never()).close()
        verify(mockMediaProjection, never()).unregisterCallback(anyNotNull())
        verify(mockMediaProjection, never()).stop()
    }

    @Test
    fun stopScreenRecord() = runBlocking {
        displayRecorder.startProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT,
            mockStoppedListener::onStopped)
        displayRecorder.startScreenRecord(TEST_DISPLAY_CONFIG)

        displayRecorder.stopScreenRecord()

        inOrder(mockVirtualDisplay, mockImageReader, mockMediaProjection).apply {
            verify(mockVirtualDisplay).release()
            verify(mockImageReader).close()
        }
        Unit
    }

    @Test
    fun stopScreenRecord_notStarted() = runBlocking {
        displayRecorder.stopScreenRecord()

        verify(mockVirtualDisplay, never()).release()
        verify(mockImageReader, never()).setOnImageAvailableListener(null, null)
        verify(mockImageReader, never()).close()
    }

    @Test
    fun resizeReportsWhenThereIsNoVirtualDisplay() = runBlocking {
        val failure = runCatching { displayRecorder.resizeDisplay(TEST_DISPLAY_CONFIG) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertFalse(displayRecorder.isCaptureGeometryReady())
    }

    @Test
    fun resizeDoesNotPublishGeometryAfterProjectionEnds() = runBlocking {
        displayRecorder.startProjection(
            TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT, mockStoppedListener::onStopped,
        )
        assertTrue(displayRecorder.startScreenRecord(TEST_DISPLAY_CONFIG))
        val callback = ArgumentCaptor.forClass(MediaProjection.Callback::class.java)
        verify(mockMediaProjection).registerCallback(callback.capture(), anyNotNull())
        doAnswer {
            callback.value.onStop()
            null
        }.`when`(mockVirtualDisplay).resize(TEST_DATA_DISPLAY_SIZE.x, TEST_DATA_DISPLAY_SIZE.y, TEST_DATA_DENSITY_DPI)

        val failure = runCatching { displayRecorder.resizeDisplay(TEST_DISPLAY_CONFIG) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertFalse(displayRecorder.isCaptureGeometryReady())
        verify(mockStoppedListener).onStopped()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun capturedContentResizeIsDeliveredOnlyForActiveProjection() = runBlocking {
        val sizes = mutableListOf<Point>()
        displayRecorder.startProjection(
            TEST_DATA_RESULT_CODE,
            TEST_DATA_PROJECTION_DATA_INTENT,
            stoppedListener = mockStoppedListener::onStopped,
            onContentResize = sizes::add,
        )

        val callback = ArgumentCaptor.forClass(MediaProjection.Callback::class.java)
        verify(mockMediaProjection).registerCallback(callback.capture(), anyNotNull())
        displayRecorder.startScreenRecord(TEST_DISPLAY_CONFIG)
        assertFalse(displayRecorder.isCaptureGeometryReady())

        callback.value.onCapturedContentResize(800, 600)
        assertTrue(displayRecorder.isCaptureGeometryReady())
        callback.value.onCapturedContentResize(600, 500)
        assertFalse(displayRecorder.isCaptureGeometryReady())
        assertTrue(displayRecorder.isCaptureAreaIncompatible())
        callback.value.onCapturedContentResize(800, 600)
        assertFalse(displayRecorder.isCaptureGeometryReady())
        displayRecorder.resizeDisplay(TEST_DISPLAY_CONFIG)
        assertTrue(displayRecorder.isCaptureGeometryReady())

        displayRecorder.stopProjection()
        callback.value.onCapturedContentResize(600, 800)

        assertEquals(listOf(Point(800, 600), Point(600, 500), Point(800, 600)), sizes)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun rotatedContentWaitsForMatchingDisplayMetricsAndAResizedReader() = runBlocking {
        displayRecorder.startProjection(
            TEST_DATA_RESULT_CODE,
            TEST_DATA_PROJECTION_DATA_INTENT,
            stoppedListener = mockStoppedListener::onStopped,
        )
        val callback = ArgumentCaptor.forClass(MediaProjection.Callback::class.java)
        verify(mockMediaProjection).registerCallback(callback.capture(), anyNotNull())
        displayRecorder.startScreenRecord(TEST_DISPLAY_CONFIG)
        callback.value.onCapturedContentResize(800, 600)
        assertTrue(displayRecorder.isCaptureGeometryReady())

        callback.value.onCapturedContentResize(600, 800)
        assertFalse(displayRecorder.isCaptureAreaIncompatible())
        assertFalse(displayRecorder.isCaptureGeometryReady())
        assertEquals(null, displayRecorder.acquireLatestBitmap())

        val portraitSize = Point(600, 800)
        val portrait = mockDisplayConfigManager.displayConfig.copy(
            sizePx = portraitSize,
            orientation = Configuration.ORIENTATION_PORTRAIT,
            rotation = Surface.ROTATION_90,
        )
        mockWhen(mockDisplayConfigManager.displayConfig).thenReturn(portrait)
        assertFalse(displayRecorder.isCaptureGeometryReady())
        displayRecorder.resizeDisplay(portrait)
        assertTrue(displayRecorder.isCaptureGeometryReady())
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun hiddenContentAndHalfTurnsInvalidateFramesUntilTheReaderIsReplaced() = runBlocking {
        var visibilityRestored = 0
        displayRecorder.startProjection(
            TEST_DATA_RESULT_CODE,
            TEST_DATA_PROJECTION_DATA_INTENT,
            stoppedListener = mockStoppedListener::onStopped,
            onContentVisibleAgain = { visibilityRestored++ },
        )
        val callback = ArgumentCaptor.forClass(MediaProjection.Callback::class.java)
        verify(mockMediaProjection).registerCallback(callback.capture(), anyNotNull())
        displayRecorder.startScreenRecord(TEST_DISPLAY_CONFIG)
        callback.value.onCapturedContentResize(800, 600)
        assertTrue(displayRecorder.isCaptureGeometryReady())

        callback.value.onCapturedContentVisibilityChanged(false)
        assertFalse(displayRecorder.isCaptureGeometryReady())
        assertEquals(null, displayRecorder.acquireLatestBitmap())
        callback.value.onCapturedContentVisibilityChanged(true)
        assertEquals(1, visibilityRestored)
        assertFalse(displayRecorder.isCaptureGeometryReady())
        displayRecorder.resizeDisplay(TEST_DISPLAY_CONFIG)
        assertTrue(displayRecorder.isCaptureGeometryReady())

        val previous = mockDisplayConfigManager.displayConfig
        val rotated = previous.copy(rotation = Surface.ROTATION_180)
        mockWhen(mockDisplayConfigManager.displayConfig).thenReturn(rotated)
        assertFalse(displayRecorder.isCaptureGeometryReady())
        displayRecorder.resizeDisplay(previous)
        assertFalse(displayRecorder.isCaptureGeometryReady())
        displayRecorder.resizeDisplay(rotated)
        assertTrue(displayRecorder.isCaptureGeometryReady())

        displayRecorder.stopProjection()
        callback.value.onCapturedContentVisibilityChanged(false)
        callback.value.onCapturedContentVisibilityChanged(true)
        assertEquals(1, visibilityRestored)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun callbacksFromAStoppedProjectionCannotAffectItsReplacement() = runBlocking {
        displayRecorder.startProjection(
            TEST_DATA_RESULT_CODE,
            TEST_DATA_PROJECTION_DATA_INTENT,
            mockStoppedListener::onStopped,
        )
        displayRecorder.stopProjection()

        val replacementSizes = mutableListOf<Point>()
        displayRecorder.startProjection(
            TEST_DATA_RESULT_CODE,
            TEST_DATA_PROJECTION_DATA_INTENT,
            mockStoppedListener::onStopped,
            onContentResize = replacementSizes::add,
        )
        assertTrue(displayRecorder.startScreenRecord(TEST_DISPLAY_CONFIG))
        val callbacks = ArgumentCaptor.forClass(MediaProjection.Callback::class.java)
        verify(mockMediaProjection, times(2)).registerCallback(callbacks.capture(), anyNotNull())
        val (retired, active) = callbacks.allValues

        retired.onCapturedContentResize(600, 500)
        retired.onCapturedContentVisibilityChanged(false)
        retired.onStop()
        active.onCapturedContentResize(800, 600)

        verify(mockStoppedListener, never()).onStopped()
        assertEquals(listOf(Point(800, 600)), replacementSizes)
        assertTrue(displayRecorder.isCaptureGeometryReady())
    }

    @Test
    fun onStoppedCallback() = runBlocking {
        displayRecorder.startProjection(TEST_DATA_RESULT_CODE, TEST_DATA_PROJECTION_DATA_INTENT,
            mockStoppedListener::onStopped)
        assertTrue(displayRecorder.startScreenRecord(TEST_DISPLAY_CONFIG))
        assertTrue(displayRecorder.isCaptureGeometryReady())

        val projectionCbCaptor = ArgumentCaptor.forClass(MediaProjection.Callback::class.java)
        verify(mockMediaProjection).registerCallback(projectionCbCaptor.capture(), anyNotNull())
        projectionCbCaptor.value.onStop()
        projectionCbCaptor.value.onStop()

        verify(mockStoppedListener).onStopped()
        assertFalse(displayRecorder.isCaptureGeometryReady())
        assertEquals(null, displayRecorder.acquireLatestBitmap())
    }

    @Test
    fun startScreenRecordReleasesResourcesWhenProjectionStopsDuringCreate() = runBlocking {
        displayRecorder.startProjection(
            TEST_DATA_RESULT_CODE,
            TEST_DATA_PROJECTION_DATA_INTENT,
            mockStoppedListener::onStopped,
        )
        val callbackCaptor = ArgumentCaptor.forClass(MediaProjection.Callback::class.java)
        verify(mockMediaProjection).registerCallback(callbackCaptor.capture(), anyNotNull())
        mockWhen(
            mockMediaProjection.createVirtualDisplay(
                anyNotNull(),
                anyInt(),
                anyInt(),
                anyInt(),
                anyInt(),
                nullable(android.view.Surface::class.java),
                nullable(VirtualDisplay.Callback::class.java),
                nullable(android.os.Handler::class.java),
            )
        ).thenAnswer {
            callbackCaptor.value.onStop()
            mockVirtualDisplay
        }

        assertFalse(displayRecorder.startScreenRecord(TEST_DISPLAY_CONFIG))
        verify(mockVirtualDisplay).release()
        verify(mockImageReader).close()
        assertFalse(displayRecorder.isCaptureGeometryReady())
    }
}
