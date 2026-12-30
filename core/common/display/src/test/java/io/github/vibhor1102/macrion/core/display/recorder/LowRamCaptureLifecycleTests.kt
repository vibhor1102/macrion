package io.github.vibhor1102.macrion.core.display.recorder

import android.graphics.Bitmap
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when` as mockWhen
import org.mockito.MockitoAnnotations
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q], shadows = [ShadowImageReader::class])
class LowRamCaptureLifecycleTests {

    @Mock private lateinit var mockBitmapRepository: BitmapRepository
    @Mock private lateinit var mockImageReader: ImageReader
    @Mock private lateinit var mockSurface: Surface

    private lateinit var proxy: ImageReaderProxy

    @Before
    fun setUp() {
        MockitoAnnotations.openMocks(this)
        ShadowImageReader.setMockInstance(mockImageReader)
        mockWhen(mockImageReader.surface).thenReturn(mockSurface)
        proxy = ImageReaderProxy(mockBitmapRepository)
    }

    @After
    fun tearDown() {
        ShadowImageReader.reset()
    }

    @Test
    fun borrowDirectPlane_closesImageAndDropsRetainedLastFrame() {
        val image = mockDirectImage(width = 8, height = 8, rowStride = 64, pixelStride = 4)
        mockWhen(mockImageReader.acquireLatestImage()).thenReturn(image, null)
        proxy.resize(Point(8, 8))

        var sawDirect = false
        val outcome = proxy.withLatestImagePlane(retainLastFrameOnBorrow = false) { buffer, offset, limit, w, h, rowStride, pixelStride ->
            sawDirect = buffer.isDirect
            assertEquals(0, offset)
            assertEquals(64 * 8, limit)
            assertEquals(8, w)
            assertEquals(8, h)
            assertEquals(64, rowStride)
            assertEquals(4, pixelStride)
            "ok"
        }

        assertTrue(sawDirect)
        assertTrue(outcome is FrameBorrowOutcome.Borrowed)
        assertEquals("ok", (outcome as FrameBorrowOutcome.Borrowed).value)
        verify(image).close()
        // Low-RAM borrow must not keep a stale lastFrame alive.
        assertNull(proxy.getLastFrame())
    }

    @Test
    fun borrowReturningNull_fallsBackUsingSameOpenImage() {
        val image = mockDirectImage(width = 4, height = 4, rowStride = 16, pixelStride = 4)
        mockWhen(mockImageReader.acquireLatestImage()).thenReturn(image)
        proxy.resize(Point(4, 4))

        val outcome = proxy.withLatestImagePlane(retainLastFrameOnBorrow = false) { _, _, _, _, _, _, _ -> null }

        assertTrue(outcome is FrameBorrowOutcome.Fallback)
        verify(image).close()
        val fallback = (outcome as FrameBorrowOutcome.Fallback).frame.bitmap
        assertNotNull(fallback)
        assertEquals(4, fallback.width)
        assertEquals(4, fallback.height)
        fallback.recycle()
    }

    @Test
    fun nonDirectBuffer_skipsBorrowAndUsesChunkedFallbackAcrossMultipleChunks() {
        // Height > FALLBACK_CHUNK_ROWS (16) to exercise multiple row chunks.
        val width = 4
        val height = 37
        val rowStride = width * 4 + 4
        val buf = ByteBuffer.allocate(rowStride * height).order(ByteOrder.BIG_ENDIAN)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val off = y * rowStride + x * 4
                buf.put(off, (y * 5 and 0xFF).toByte()) // R
                buf.put(off + 1, (x * 40 and 0xFF).toByte()) // G
                buf.put(off + 2, 0x7F.toByte()) // B
                buf.put(off + 3, 0xFF.toByte()) // A
            }
        }
        val image = mockImageWithBuffer(width, height, rowStride, 4, buf)
        mockWhen(mockImageReader.acquireLatestImage()).thenReturn(image)
        proxy.resize(Point(width, height))

        var borrowInvoked = false
        val outcome = proxy.withLatestImagePlane(retainLastFrameOnBorrow = false) { _, _, _, _, _, _, _ ->
            borrowInvoked = true
            "should-not-happen"
        }

        assertTrue(!borrowInvoked)
        assertTrue(outcome is FrameBorrowOutcome.Fallback)
        verify(image).close()
        val bitmap = (outcome as FrameBorrowOutcome.Fallback).frame.bitmap
        for (y in listOf(0, 15, 16, 31, 32, 36)) {
            val expected = (0xFF shl 24) or ((y * 5 and 0xFF) shl 16) or ((2 * 40 and 0xFF) shl 8) or 0x7F
            assertEquals("pixel mismatch at y=$y", expected, bitmap.getPixel(2, y))
        }
        bitmap.recycle()
    }

    @Test
    fun borrowFailure_closesImageAndThrowsScreenCaptureException() {
        val image = mockDirectImage(width = 4, height = 4, rowStride = 16, pixelStride = 4)
        mockWhen(mockImageReader.acquireLatestImage()).thenReturn(image)
        proxy.resize(Point(4, 4))

        assertThrows(ScreenCaptureException::class.java) {
            proxy.withLatestImagePlane(retainLastFrameOnBorrow = false) { _, _, _, _, _, _, _ ->
                throw RuntimeException("simulated native failure")
            }
        }
        verify(image).close()
    }

    @Test
    fun resizeAndClose_clearStateAndReturnNoFrame() {
        val image = mockDirectImage(width = 4, height = 4, rowStride = 16, pixelStride = 4)
        mockWhen(mockImageReader.acquireLatestImage()).thenReturn(image, null)
        proxy.resize(Point(4, 4))
        val first = proxy.withLatestImagePlane(retainLastFrameOnBorrow = false) { _, _, _, _, _, _, _ -> "ok" }
        assertTrue(first is FrameBorrowOutcome.Borrowed)

        proxy.resize(Point(8, 8))
        val afterResize = proxy.withLatestImagePlane(retainLastFrameOnBorrow = false) { _, _, _, _, _, _, _ -> "nope" }
        assertEquals(FrameBorrowOutcome.NoFrame, afterResize)

        proxy.close()
        val afterClose = proxy.withLatestImagePlane(retainLastFrameOnBorrow = false) { _, _, _, _, _, _, _ -> "nope" }
        assertEquals(FrameBorrowOutcome.NoFrame, afterClose)
    }

    private fun mockDirectImage(width: Int, height: Int, rowStride: Int, pixelStride: Int): Image {
        val direct = ByteBuffer.allocateDirect(rowStride * height)
        return mockImageWithBuffer(width, height, rowStride, pixelStride, direct)
    }

    private fun mockImageWithBuffer(
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        buffer: ByteBuffer,
    ): Image {
        val image = mock(Image::class.java)
        val plane = mock(Image.Plane::class.java)
        mockWhen(plane.pixelStride).thenReturn(pixelStride)
        mockWhen(plane.rowStride).thenReturn(rowStride)
        mockWhen(plane.buffer).thenReturn(buffer)
        mockWhen(image.width).thenReturn(width)
        mockWhen(image.height).thenReturn(height)
        mockWhen(image.planes).thenReturn(arrayOf(plane))
        return image
    }
}
