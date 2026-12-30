package io.github.vibhor1102.macrion.core.bitmaps

import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConditionImageDigestTests {
    @get:Rule
    val directory = TemporaryFolder()

    @Test
    fun digestMatchesRawSha256AndUpdatesAcrossEditDeleteAndClear() = runTest {
        val dataSource = ConditionBitmapsDataSource(StandardTestDispatcher(testScheduler), directory.root)
        val repository = BitmapRepositoryImpl(BitmapLRUCache(), dataSource)

        val first = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val path = repository.createImageConditionBitmap(first)
        val file = File(directory.root, path)
        val expectedFirst = sha256Hex(file.readBytes())

        assertEquals(expectedFirst, repository.getConditionImageDigest(path))
        // Repeated read within same session hits cached digest.
        assertEquals(expectedFirst, repository.getConditionImageDigest(path))

        // Overwrite with different image content (simulating edit/reimport).
        val second = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        file.outputStream().use { assertTrue(second.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        val expectedSecond = sha256Hex(file.readBytes())
        assertNotEquals(expectedFirst, expectedSecond)

        // New session clears cached digests, exposing the fresh content hash.
        repository.clearCache()
        assertEquals(expectedSecond, repository.getConditionImageDigest(path))

        // Missing or non-PNG returns null safely.
        assertNull(repository.getConditionImageDigest("missing.png"))
        assertNull(repository.getConditionImageDigest("legacy_raw"))

        // Deletion clears digest entry and removes file.
        repository.deleteImageConditionBitmaps(listOf(path))
        assertNull(repository.getConditionImageDigest(path))
    }

    @Test
    fun robolectricDecodeVsDigestLatencyAndOriginalUnchanged() = runTest {
        val dataSource = ConditionBitmapsDataSource(StandardTestDispatcher(testScheduler), directory.root)
        val repository = BitmapRepositoryImpl(BitmapLRUCache(), dataSource)

        val count = 40
        val paths = ArrayList<String>(count)
        val originalSizes = LongArray(count)
        for (i in 0 until count) {
            val bmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
            for (y in 0 until 256 step 4) {
                for (x in 0 until 256 step 4) {
                    val color = Color.argb(
                        if ((x + y) % 32 == 0) 128 else 255,
                        (x + i * 7) and 0xFF,
                        (y + i * 13) and 0xFF,
                        ((x xor y) + i * 17) and 0xFF,
                    )
                    bmp.setPixel(x, y, color)
                }
            }
            val p = repository.createImageConditionBitmap(bmp)
            bmp.recycle()
            paths.add(p)
            originalSizes[i] = File(directory.root, p).length()
        }

        // Measure cold PNG decode (bounds + pixel) via production BitmapRepository.
        repository.clearCache()
        val decodeStartNs = System.nanoTime()
        for (p in paths) {
            val decoded = requireNotNull(repository.getImageConditionBitmap(p, 160, 160))
            assertTrue(decoded.width >= 160 && decoded.height >= 160)
        }
        val decodeMs = (System.nanoTime() - decodeStartNs) / 1_000_000.0

        // Measure cold streaming SHA-256 digest via production BitmapRepository (fresh cache).
        repository.clearCache()
        val digestStartNs = System.nanoTime()
        for (p in paths) {
            val digest = requireNotNull(repository.getConditionImageDigest(p))
            assertEquals(64, digest.length)
        }
        val digestMs = (System.nanoTime() - digestStartNs) / 1_000_000.0

        println(
            "ROBOLECTRIC_BENCH count=$count pngBytes=${originalSizes.sum()} " +
                "decodeMs=${"%.2f".format(decodeMs)} digestMs=${"%.2f".format(digestMs)}",
        )

        // Originals must remain completely untouched.
        for (i in 0 until count) {
            assertEquals(originalSizes[i], File(directory.root, paths[i]).length())
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
