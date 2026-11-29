/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.core.bitmaps

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LegacyImageMigrationTests {
    @get:Rule
    val directory = TemporaryFolder()

    @Test
    fun conversionPublishesAPngAndRetainsTheRawSourceForRetry() = runTest {
        val pixelData = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888).let { bitmap ->
            bitmap.eraseColor(Color.MAGENTA)
            ByteBuffer.allocate(bitmap.byteCount).also(bitmap::copyPixelsToBuffer).array()
        }
        val source = directory.newFile("Condition_123").apply { writeBytes(pixelData) }
        val dataSource = ConditionBitmapsDataSource(StandardTestDispatcher(testScheduler), directory.root)
        val repository = BitmapRepositoryImpl(BitmapLRUCache(), dataSource)

        val pngPath = requireNotNull(repository.migrateImageConditionBitmap(source.name, 3, 2))
        val png = requireNotNull(BitmapFactory.decodeFile(File(directory.root, pngPath).absolutePath))
        assertEquals(3, png.width)
        assertEquals(2, png.height)
        assertEquals(Color.MAGENTA, png.getPixel(1, 1))
        assertArrayEquals(pixelData, source.readBytes())
        assertEquals(pngPath, repository.migrateImageConditionBitmap(source.name, 3, 2))
    }
}
