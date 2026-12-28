/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.display.recorder

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.view.Surface

import androidx.test.ext.junit.runners.AndroidJUnit4

import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.display.shadows.ShadowImageReader

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

import org.mockito.Mock
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when` as mockWhen
import org.mockito.MockitoAnnotations

import org.robolectric.annotation.Config

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Test the [ImageReaderProxy] class. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q], shadows = [ShadowImageReader::class])
class ImageReaderProxyTests {

    private companion object {
        private const val WIDTH = 1080
        private const val HEIGHT = 1920
        private val SIZE = Point(WIDTH, HEIGHT)

        private const val WIDTH_2 = 720
        private const val HEIGHT_2 = 1280
        private val SIZE_2 = Point(WIDTH_2, HEIGHT_2)
    }

    @Mock private lateinit var mockBitmapRepository: BitmapRepository
    @Mock private lateinit var mockImageReader: ImageReader
    @Mock private lateinit var mockSurface: Surface
    @Mock private lateinit var mockImage: Image
    @Mock private lateinit var mockBitmap: Bitmap

    private lateinit var imageReaderProxy: ImageReaderProxy

    @Before
    fun setUp() {
        MockitoAnnotations.openMocks(this)

        ShadowImageReader.setMockInstance(mockImageReader)
        mockWhen(mockImageReader.surface).thenReturn(mockSurface)

        imageReaderProxy = ImageReaderProxy(mockBitmapRepository)
    }

    @After
    fun tearDown() {
        ShadowImageReader.reset()
    }

    // ---- resize ----

    @Test
    fun resize_createsNewImageReader() {
        imageReaderProxy.resize(SIZE)

        assertEquals(1, ShadowImageReader.getInstanceCreationCount())
    }

    @Test
    fun resize_surfaceIsFromNewReader() {
        imageReaderProxy.resize(SIZE)

        assertEquals(mockSurface, imageReaderProxy.surface)
    }

    @Test
    fun resize_closesOldReader() {
        imageReaderProxy.resize(SIZE)
        imageReaderProxy.resize(SIZE_2)

        verify(mockImageReader).close()
    }

    @Test
    fun resize_createsSecondReaderAfterFirst() {
        imageReaderProxy.resize(SIZE)
        imageReaderProxy.resize(SIZE_2)

        assertEquals(2, ShadowImageReader.getInstanceCreationCount())
    }

    @Test
    fun failedResizeKeepsThePreviousReaderOpenForCleanup() {
        imageReaderProxy.resize(SIZE)
        ShadowImageReader.reset()

        assertThrows(IllegalStateException::class.java) { imageReaderProxy.resize(SIZE_2) }

        assertEquals(mockSurface, imageReaderProxy.surface)
        verify(mockImageReader, never()).close()
        imageReaderProxy.close()
        verify(mockImageReader).close()
    }

    // ---- close ----

    @Test
    fun close_closesReader() {
        imageReaderProxy.resize(SIZE)
        imageReaderProxy.close()

        verify(mockImageReader).close()
    }

    @Test
    fun close_withoutResize_doesNotCrash() {
        // Should not throw even though no reader was created
        imageReaderProxy.close()

        verify(mockImageReader, never()).close()
    }

    @Test
    fun close_makesGetLastFrameReturnNull() {
        imageReaderProxy.resize(SIZE)
        imageReaderProxy.close()

        assertNull(imageReaderProxy.getLastFrame())
    }

    // ---- getLastFrame ----

    @Test
    fun getLastFrame_withoutResize_returnsNull() {
        assertNull(imageReaderProxy.getLastFrame())
    }

    @Test
    fun getLastFrame_newFrameAvailable_returnsBitmap() {
        setupImageMock(mockImage, WIDTH, HEIGHT)
        mockWhen(mockBitmapRepository.getDisplayRecorderBitmap(WIDTH, HEIGHT)).thenReturn(mockBitmap)
        mockWhen(mockBitmap.width).thenReturn(WIDTH)
        mockWhen(mockBitmap.height).thenReturn(HEIGHT)
        mockWhen(mockImageReader.acquireLatestImage()).thenReturn(mockImage)
        imageReaderProxy.resize(SIZE)

        val result = imageReaderProxy.getLastFrame()

        assertEquals(mockBitmap, result)
    }

    @Test
    fun getLastFrame_noNewFrame_returnsCachedFrame() {
        setupImageMock(mockImage, WIDTH, HEIGHT)
        mockWhen(mockBitmapRepository.getDisplayRecorderBitmap(WIDTH, HEIGHT)).thenReturn(mockBitmap)
        mockWhen(mockBitmap.width).thenReturn(WIDTH)
        mockWhen(mockBitmap.height).thenReturn(HEIGHT)
        // First call returns an image, second returns null
        mockWhen(mockImageReader.acquireLatestImage())
            .thenReturn(mockImage)
            .thenReturn(null)
        imageReaderProxy.resize(SIZE)

        imageReaderProxy.getLastFrame() // primes the cache
        val result = imageReaderProxy.getLastFrame()

        assertEquals(mockBitmap, result)
    }

    @Test
    fun getLastFrame_afterResize_doesNotReturnStaleFrame() {
        setupImageMock(mockImage, WIDTH, HEIGHT)
        mockWhen(mockBitmapRepository.getDisplayRecorderBitmap(WIDTH, HEIGHT)).thenReturn(mockBitmap)
        mockWhen(mockBitmap.width).thenReturn(WIDTH)
        mockWhen(mockBitmap.height).thenReturn(HEIGHT)
        mockWhen(mockImageReader.acquireLatestImage())
            .thenReturn(mockImage) // first resize: frame available
            .thenReturn(null)       // second resize: no new frame yet
        imageReaderProxy.resize(SIZE)
        imageReaderProxy.getLastFrame() // cache a frame from the first reader

        imageReaderProxy.resize(SIZE_2) // resize resets lastFrame

        assertNull(imageReaderProxy.getLastFrame())
    }

    @Test
    fun getLastFrame_runtimeException_throwsScreenCaptureException() {
        mockWhen(mockImageReader.acquireLatestImage()).thenThrow(RuntimeException("gralloc lock failed"))
        imageReaderProxy.resize(SIZE)

        assertThrows(ScreenCaptureException::class.java) {
            imageReaderProxy.getLastFrame()
        }
    }

    @Test
    fun getLastFrame_unsupportedOperationException_returnsNull() {
        mockWhen(mockImageReader.acquireLatestImage()).thenThrow(UnsupportedOperationException("unsupported format"))
        imageReaderProxy.resize(SIZE)

        assertNull(imageReaderProxy.getLastFrame())
    }

    @Test
    fun failureToCloseAnImageInvalidatesTheCachedFrame() {
        setupImageMock(mockImage, 1, 1)
        val incomplete = mock(Image::class.java)
        setupImageMock(incomplete, 1, 1)
        doThrow(UnsupportedOperationException("Unable to release image")).`when`(incomplete).close()
        val output = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        mockWhen(mockBitmapRepository.getDisplayRecorderBitmap(1, 1)).thenReturn(output)
        mockWhen(mockImageReader.acquireLatestImage()).thenReturn(mockImage, incomplete, null, mockImage)
        imageReaderProxy.resize(Point(1, 1))

        assertEquals(output, imageReaderProxy.getLastFrame())
        assertNull(imageReaderProxy.getLastFrame())
        assertNull(imageReaderProxy.getLastFrame())
        assertEquals(output, imageReaderProxy.getLastFrame())
    }

    @Test
    fun paddedRowsReadRgbaBytesAtThePlanePositionAndStride() {
        val colors = listOf(0xff1234ab.toInt(), 0xff78de09.toInt(), 0xffa610cd.toInt(), 0xff35bcfe.toInt())
        for (pixelStride in listOf(4, 8)) {
            val rowStride = 2 * pixelStride + 4
            val start = 3
            val finalPixel = start + rowStride + pixelStride
            val buffer = ByteBuffer.allocate(finalPixel + 4).order(ByteOrder.LITTLE_ENDIAN)
            colors.forEachIndexed { index, argb ->
                val offset = start + (index / 2) * rowStride + (index % 2) * pixelStride
                buffer.put(offset, (argb ushr 16).toByte())
                buffer.put(offset + 1, (argb ushr 8).toByte())
                buffer.put(offset + 2, argb.toByte())
                buffer.put(offset + 3, (argb ushr 24).toByte())
            }
            buffer.position(start)
            val plane = mock(Image.Plane::class.java)
            mockWhen(plane.pixelStride).thenReturn(pixelStride)
            mockWhen(plane.rowStride).thenReturn(rowStride)
            mockWhen(plane.buffer).thenReturn(buffer)
            mockWhen(mockImage.width).thenReturn(2)
            mockWhen(mockImage.height).thenReturn(2)
            mockWhen(mockImage.planes).thenReturn(arrayOf(plane))
            mockWhen(mockImageReader.acquireLatestImage()).thenReturn(mockImage)
            val output = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            mockWhen(mockBitmapRepository.getDisplayRecorderBitmap(2, 2)).thenReturn(output)

            imageReaderProxy.resize(Point(2, 2))
            assertEquals(output, imageReaderProxy.getLastFrame())
            assertEquals(colors, colors.indices.map { index -> output.getPixel(index % 2, index / 2) })
            assertEquals(start, buffer.position())
        }
    }

    @Test
    fun screenshotDoesNotOverwriteTheFrameBeingReadByDetection() {
        fun frame(rgba: Int): Image {
            val image = mock(Image::class.java)
            val plane = mock(Image.Plane::class.java)
            mockWhen(image.width).thenReturn(1)
            mockWhen(image.height).thenReturn(1)
            mockWhen(image.planes).thenReturn(arrayOf(plane))
            mockWhen(plane.pixelStride).thenReturn(4)
            mockWhen(plane.rowStride).thenReturn(8)
            mockWhen(plane.buffer).thenReturn(ByteBuffer.allocate(4).apply { putInt(0, rgba) })
            return image
        }

        val detectionBitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        mockWhen(mockBitmapRepository.getDisplayRecorderBitmap(1, 1)).thenReturn(detectionBitmap)
        val redFrame = frame(0xff0000ff.toInt())
        val blueFrame = frame(0x0000ffff)
        mockWhen(mockImageReader.acquireLatestImage()).thenReturn(redFrame, blueFrame, null)
        imageReaderProxy.resize(Point(1, 1))

        assertEquals(detectionBitmap, imageReaderProxy.getLastFrame())
        val screenshotFrame = requireNotNull(imageReaderProxy.getLastFrameForScreenshot())

        assertEquals(Color.BLUE, screenshotFrame.getPixel(0, 0))
        assertEquals(Color.RED, detectionBitmap.getPixel(0, 0))
        assertEquals(screenshotFrame, imageReaderProxy.getLastFrame())
    }

    @Test
    fun frameGenerationTracksNewFramesScreenshotsResizeCloseAndFailure() {
        setupImageMock(mockImage, WIDTH, HEIGHT)
        mockWhen(mockBitmapRepository.getDisplayRecorderBitmap(WIDTH, HEIGHT)).thenReturn(mockBitmap)
        mockWhen(mockBitmap.width).thenReturn(WIDTH)
        mockWhen(mockBitmap.height).thenReturn(HEIGHT)
        mockWhen(mockImageReader.acquireLatestImage())
            .thenReturn(mockImage, null, mockImage, null)

        imageReaderProxy.resize(SIZE)
        val first = requireNotNull(imageReaderProxy.getLastFrameWithGeneration())
        val repeated = requireNotNull(imageReaderProxy.getLastFrameWithGeneration())
        assertEquals(first.generation, repeated.generation)

        val second = requireNotNull(imageReaderProxy.getLastFrameWithGeneration())
        assertEquals(first.generation + 1, second.generation)

        // Resize clears lastFrame and advances generation so recreated readers never collide.
        imageReaderProxy.resize(SIZE_2)
        assertNull(imageReaderProxy.getLastFrameWithGeneration())
        imageReaderProxy.close()
        assertNull(imageReaderProxy.getLastFrameWithGeneration())
    }

    @Test
    fun screenshotNewFrameAdvancesGenerationAndFailureClearsLastFrame() {
        val frame1 = mock(Image::class.java)
        val frame2 = mock(Image::class.java)
        setupImageMock(frame1, 1, 1)
        setupImageMock(frame2, 1, 1)
        val output = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        mockWhen(mockBitmapRepository.getDisplayRecorderBitmap(1, 1)).thenReturn(output)
        mockWhen(mockImageReader.acquireLatestImage())
            .thenReturn(frame1, frame2, null)
            .thenThrow(RuntimeException("gralloc lock failed"))

        imageReaderProxy.resize(Point(1, 1))
        val gen1 = requireNotNull(imageReaderProxy.getLastFrameWithGeneration()).generation
        requireNotNull(imageReaderProxy.getLastFrameForScreenshot())
        val genAfterShot = requireNotNull(imageReaderProxy.getLastFrameWithGeneration()).generation
        assertEquals(gen1 + 1, genAfterShot)

        assertThrows(ScreenCaptureException::class.java) { imageReaderProxy.getLastFrameWithGeneration() }
        // Next empty read must not return the previous frame after a copy/lock failure.
        org.mockito.Mockito.doReturn(null).`when`(mockImageReader).acquireLatestImage()
        assertNull(imageReaderProxy.getLastFrameWithGeneration())
    }

    // ---- helpers ----

    /**
     * Sets up a mock [Image] with the minimal plane/buffer structure needed for [ImageReaderProxy.getLastFrame]
     * to complete the pixel-copy path without crashing.
     *
     * We set rowStride == width * pixelStride so the "no padding" branch is taken, which calls
     * [Bitmap.copyPixelsFromBuffer] — the simplest path with the fewest moving parts.
     */
    private fun setupImageMock(image: Image, width: Int, height: Int) {
        mockWhen(image.width).thenReturn(width)
        mockWhen(image.height).thenReturn(height)

        val pixelStride = 4
        val rowStride = width * pixelStride
        val buffer = ByteBuffer.allocate(rowStride * height)

        val plane = mock(Image.Plane::class.java)
        mockWhen(plane.pixelStride).thenReturn(pixelStride)
        mockWhen(plane.rowStride).thenReturn(rowStride)
        mockWhen(plane.buffer).thenReturn(buffer)
        mockWhen(image.planes).thenReturn(arrayOf(plane))
    }
}
