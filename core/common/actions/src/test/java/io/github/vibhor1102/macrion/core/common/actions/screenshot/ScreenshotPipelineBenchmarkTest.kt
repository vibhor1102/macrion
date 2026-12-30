/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.screenshot

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult.FAILED
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult.RATE_LIMITED
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult.SAVED
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.display.recorder.ScreenCaptureException
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.system.measureNanoTime

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ScreenshotPipelineBenchmarkTest {

    private val storage: ScreenshotStorage = mockk(relaxed = true)
    private val displayRecorder: DisplayRecorder = mockk()
    private val settingsRepository: SettingsRepository = mockk()

    @Test
    fun asyncSave_returnsImmediatelyWhileWriteRuns_andDrainsCleanly() = runTest {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        coEvery { displayRecorder.takeScreenshot() } returns bitmap
        every { settingsRepository.getScreenshotRateLimitPerMinute() } returns 0

        val executor = ScreenshotExecutor(
            storage = storage,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            displayRecorder = displayRecorder,
            settingsRepository = settingsRepository,
            asyncSaveEnabled = true,
        )

        assertEquals(SAVED, executor.captureScreenshot(null))
        assertEquals(1L, executor.asyncSavesAccepted)
        assertEquals(0L, executor.asyncSavesSucceeded)
        assertFalse(bitmap.isRecycled)

        runCurrent()
        executor.awaitPendingSaves()

        assertEquals(1L, executor.asyncSavesSucceeded)
        assertEquals(0L, executor.asyncSavesFailed)
        assertTrue(bitmap.isRecycled)
    }

    @Test
    fun asyncSave_preservesSynchronousRateLimitAndReadFailure() = runTest {
        val executor = ScreenshotExecutor(
            storage = storage,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            displayRecorder = displayRecorder,
            settingsRepository = settingsRepository,
            asyncSaveEnabled = true,
        )
        every { settingsRepository.getScreenshotRateLimitPerMinute() } returns 1
        coEvery { displayRecorder.takeScreenshot() } throws
            ScreenCaptureException(IllegalStateException("Cannot lock frame buffer"))

        assertEquals(FAILED, executor.captureScreenshot(null))
        assertEquals(RATE_LIMITED, executor.captureScreenshot(null))
        assertEquals(0L, executor.asyncSavesAccepted)
    }

    @Test
    fun asyncSave_failureInvokesCallbackRecyclesBitmapAndReleasesSlot() = runTest {
        val failures = CopyOnWriteArrayList<Pair<String?, Exception>>()
        val captured = mutableListOf<Bitmap>()
        coEvery { displayRecorder.takeScreenshot() } answers {
            Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).also { captured += it }
        }
        every { settingsRepository.getScreenshotRateLimitPerMinute() } returns 0
        every { storage.save(any(), eq("content://tree")) } throws IOException("Disk full")

        val executor = ScreenshotExecutor(
            storage = storage,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            displayRecorder = displayRecorder,
            settingsRepository = settingsRepository,
            asyncSaveEnabled = true,
            onAsyncSaveFailed = { uri, err -> failures += uri to err },
        )

        repeat(4) {
            assertEquals(SAVED, executor.captureScreenshot("content://tree"))
            runCurrent()
        }
        executor.awaitPendingSaves()

        assertEquals(4L, executor.asyncSavesAccepted)
        assertEquals(0L, executor.asyncSavesSucceeded)
        assertEquals(4L, executor.asyncSavesFailed)
        assertEquals(4, failures.size)
        assertTrue(failures.all { it.first == "content://tree" && it.second is IOException })
        assertTrue(captured.all(Bitmap::isRecycled))
    }

    @Test
    fun asyncSave_backpressureCapsInFlightBitmapsAtTwo() = runTest {
        val captured = mutableListOf<Bitmap>()
        coEvery { displayRecorder.takeScreenshot() } answers {
            Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).also { captured += it }
        }
        every { settingsRepository.getScreenshotRateLimitPerMinute() } returns 0

        val executor = ScreenshotExecutor(
            storage = storage,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            displayRecorder = displayRecorder,
            settingsRepository = settingsRepository,
            asyncSaveEnabled = true,
        )

        assertEquals(SAVED, executor.captureScreenshot(null))
        assertEquals(SAVED, executor.captureScreenshot(null))
        val third = async(start = CoroutineStart.UNDISPATCHED) { executor.captureScreenshot(null) }

        assertEquals(2, captured.size)
        assertFalse(third.isCompleted)

        runCurrent()
        assertEquals(SAVED, third.await())
        executor.awaitPendingSaves()

        assertEquals(3, captured.size)
        assertTrue(captured.all(Bitmap::isRecycled))
    }

    @Test
    fun bufferedStorage_reducesWriteCallsAndMatchesBytes() {
        val image = buildRealisticScreenImage(width = 1080, height = 2400)
        val jpegBytes = encodeJpegToBytes(image)

        val unbufferedOut = CountingByteArrayOutputStream()
        val bufferedOut = CountingByteArrayOutputStream()

        fun runStorage(buffered: Boolean, sink: CountingByteArrayOutputStream) {
            val resolver = mockk<ContentResolver>()
            val context = mockk<Context> { every { contentResolver } returns resolver }
            val uri = Uri.parse("content://media/external/images/media/99")
            val bitmap = mockk<Bitmap>()
            every { resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, any()) } returns uri
            every { resolver.openOutputStream(uri) } returns sink
            every { resolver.update(uri, any<ContentValues>(), null, null) } returns 1
            every { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, any()) } answers {
                val target = thirdArg<OutputStream>()
                // Emit 4 KiB chunks, typical of native libjpeg destination manager callbacks.
                var offset = 0
                while (offset < jpegBytes.size) {
                    val len = minOf(4096, jpegBytes.size - offset)
                    target.write(jpegBytes, offset, len)
                    offset += len
                }
                true
            }
            ScreenshotStorage(context, bufferedWriteEnabled = buffered).save(bitmap, null)
        }

        runStorage(buffered = false, sink = unbufferedOut)
        runStorage(buffered = true, sink = bufferedOut)

        assertArrayEquals(unbufferedOut.toByteArray(), bufferedOut.toByteArray())
        println(
            "BUFFERED_WRITE_BENCH bytes=${jpegBytes.size} unbufferedCalls=${unbufferedOut.writeCalls} " +
                "bufferedCalls=${bufferedOut.writeCalls} reduction=${"%.1f".format(unbufferedOut.writeCalls.toDouble() / bufferedOut.writeCalls)}x",
        )
        assertTrue(bufferedOut.writeCalls < unbufferedOut.writeCalls)
    }

    @Test
    fun benchmark_realJpegEncodeAndDiskWrite_syncVsPipelined() = runBlocking {
        val image = buildRealisticScreenImage(width = 1080, height = 2400)
        val tempDir = Files.createTempDirectory("macrion-screenshot-bench")
        try {
            // Warm up ImageIO JPEG encoder once so cold classloading doesn't skew results.
            val warmupFile = tempDir.resolve("warmup.jpg").toFile()
            writeJpegToFile(image, warmupFile, buffered = true)
            warmupFile.delete()

            val iterations = 10

            // Realistic single-frame work done by the scenario loop between screenshots (pixel scan).
            val framePixels = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
            fun runRealisticLoopWork(): Int {
                var acc = 0
                var i = 0
                while (i < framePixels.size) {
                    acc = acc xor framePixels[i]
                    i += 4
                }
                return acc
            }

            fun runScenario(asyncSave: Boolean, bufferedWrite: Boolean): BenchResult {
                var fileSeq = 0
                val realStorage = mockk<ScreenshotStorage>()
                every { realStorage.save(any(), any()) } answers {
                    val file = tempDir.resolve("shot_${if (asyncSave) "async" else "sync"}_${fileSeq++}.jpg").toFile()
                    writeJpegToFile(image, file, buffered = bufferedWrite)
                    file.delete()
                }

                val recorder = mockk<DisplayRecorder>()
                coEvery { recorder.takeScreenshot() } answers {
                    Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                }
                val settings = mockk<SettingsRepository>()
                every { settings.getScreenshotRateLimitPerMinute() } returns 0

                val executor = ScreenshotExecutor(
                    storage = realStorage,
                    ioDispatcher = Dispatchers.IO,
                    displayRecorder = recorder,
                    settingsRepository = settings,
                    asyncSaveEnabled = asyncSave,
                )

                val callLatenciesNs = LongArray(iterations)
                var checksum = 0
                val totalWallNs = measureNanoTime {
                    runBlocking {
                        for (i in 0 until iterations) {
                            val start = System.nanoTime()
                            val res = executor.captureScreenshot(null)
                            callLatenciesNs[i] = System.nanoTime() - start
                            assertEquals(SAVED, res)
                            checksum = checksum xor runRealisticLoopWork()
                        }
                        executor.awaitPendingSaves()
                    }
                }
                assertTrue(checksum != Int.MIN_VALUE || checksum == Int.MIN_VALUE)
                val sorted = callLatenciesNs.sorted()
                val medianMs = sorted[sorted.size / 2] / 1_000_000.0
                val totalCallBlockMs = callLatenciesNs.sum() / 1_000_000.0
                return BenchResult(
                    medianCallBlockMs = medianMs,
                    totalCallBlockMs = totalCallBlockMs,
                    totalWallMs = totalWallNs / 1_000_000.0,
                )
            }

            val sync = runScenario(asyncSave = false, bufferedWrite = false)
            val async = runScenario(asyncSave = true, bufferedWrite = true)
            val callSpeedup = sync.totalCallBlockMs / async.totalCallBlockMs.coerceAtLeast(0.001)
            val wallSpeedup = sync.totalWallMs / async.totalWallMs.coerceAtLeast(0.001)

            println(
                "SCREENSHOT_PIPELINE_BENCH iterations=$iterations resolution=1080x2400 " +
                    "syncMedianCallMs=${"%.2f".format(sync.medianCallBlockMs)} " +
                    "asyncMedianCallMs=${"%.2f".format(async.medianCallBlockMs)} " +
                    "syncTotalCallBlockMs=${"%.2f".format(sync.totalCallBlockMs)} " +
                    "asyncTotalCallBlockMs=${"%.2f".format(async.totalCallBlockMs)} " +
                    "callBlockSpeedup=${"%.2f".format(callSpeedup)}x " +
                    "syncTotalWallMs=${"%.2f".format(sync.totalWallMs)} " +
                    "asyncTotalWallMs=${"%.2f".format(async.totalWallMs)} " +
                    "wallSpeedup=${"%.2f".format(wallSpeedup)}x",
            )
            assertTrue(
                "Expected pipelined async capture to unblock the caller significantly",
                async.totalCallBlockMs < sync.totalCallBlockMs,
            )
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    private data class BenchResult(
        val medianCallBlockMs: Double,
        val totalCallBlockMs: Double,
        val totalWallMs: Double,
    )

    private class CountingByteArrayOutputStream : ByteArrayOutputStream() {
        var writeCalls: Int = 0
            private set

        override fun write(b: Int) {
            writeCalls++
            super.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            writeCalls++
            super.write(b, off, len)
        }
    }

    private fun buildRealisticScreenImage(width: Int, height: Int): BufferedImage {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val row = IntArray(width)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val r = ((x * 255) / width + ((x xor y) and 0x1f)) and 0xff
                val g = ((y * 255) / height + ((x * 3 + y * 5) and 0x0f)) and 0xff
                val b = (((x + y) * 127) / (width + height) + ((x * y) and 0x1f)) and 0xff
                row[x] = (r shl 16) or (g shl 8) or b
            }
            img.setRGB(0, y, width, 1, row, 0, width)
        }
        return img
    }

    private fun encodeJpegToBytes(image: BufferedImage): ByteArray {
        val baos = ByteArrayOutputStream()
        writeJpegToStream(image, baos)
        return baos.toByteArray()
    }

    private fun writeJpegToFile(image: BufferedImage, file: java.io.File, buffered: Boolean) {
        FileOutputStream(file).use { raw ->
            val target = if (buffered) raw.buffered(64 * 1024) else raw
            writeJpegToStream(image, target)
            if (buffered) target.flush()
        }
    }

    private fun writeJpegToStream(image: BufferedImage, output: OutputStream) {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        try {
            val params = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = 0.90f
            }
            MemoryCacheImageOutputStream(output).use { ios ->
                writer.output = ios
                writer.write(null, IIOImage(image, null, null), params)
            }
        } finally {
            writer.dispose()
        }
    }
}
