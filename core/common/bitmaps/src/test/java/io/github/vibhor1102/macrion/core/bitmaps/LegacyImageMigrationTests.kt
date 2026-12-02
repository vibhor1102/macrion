/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.core.bitmaps

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LegacyImageMigrationTests {
    @get:Rule
    val directory = TemporaryFolder()

    @Test
    fun deletionSkipsMissingFilesAndEvictsEachCachedSize() = runTest {
        val dataSource = ConditionBitmapsDataSource(StandardTestDispatcher(testScheduler), directory.root)
        val repository = BitmapRepositoryImpl(BitmapLRUCache(), dataSource)
        val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val deleted = repository.createImageConditionBitmap(image)
        val kept = repository.createImageConditionBitmap(image)
        requireNotNull(repository.getImageConditionBitmap(deleted, 16, 16))

        repository.deleteImageConditionBitmaps(listOf("missing.png", deleted))

        assertFalse(directory.root.resolve(deleted).exists())
        assertNull(repository.getImageConditionBitmap(deleted, 32, 32))
        assertNull(repository.getImageConditionBitmap(deleted, 16, 16))
        assertTrue(directory.root.resolve(kept).isFile)
    }

    @Test
    fun conditionImageDecodeRejectsInvertedDimensionsButPreservesTheFullSizeRequest() = runTest {
        val dataSource = ConditionBitmapsDataSource(StandardTestDispatcher(testScheduler), directory.root)
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val path = dataSource.createConditionBitmap(bitmap)

        assertNull(dataSource.loadBitmap(path, -1, 16))
        assertNull(dataSource.loadBitmap(path, 16, -1))
        assertEquals(32, dataSource.loadBitmap(path, 0, 16)?.width)
        assertEquals(16, dataSource.loadBitmap(path, 16, 16)?.width)
    }

    @Test
    fun malformedPngRemainsOnDiskAndDoesNotPopulateTheCache() = runTest {
        val dataSource = ConditionBitmapsDataSource(StandardTestDispatcher(testScheduler), directory.root)
        val repository = BitmapRepositoryImpl(BitmapLRUCache(), dataSource)
        val file = directory.newFile("Condition_1.png").apply { writeText("Invalid PNG") }

        assertNull(repository.getImageConditionBitmap(file.name, 16, 16))
        assertEquals("Invalid PNG", file.readText())

        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        assertEquals(16, repository.getImageConditionBitmap(file.name, 16, 16)?.width)
    }

    @Test
    fun discardingAnIdenticalCaptureKeepsTheSavedImage() = runTest {
        val dataSource = ConditionBitmapsDataSource(StandardTestDispatcher(testScheduler), directory.root)
        val repository = BitmapRepositoryImpl(BitmapLRUCache(), dataSource)
        val image = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        val saved = repository.createImageConditionBitmap(image)
        val draft = repository.createImageConditionBitmap(image)

        assertNotEquals(saved, draft)
        assertTrue(draft.matches(Regex("""Condition_-?[0-9]+\.png""")))
        repository.deleteImageConditionBitmaps(listOf(draft))

        assertFalse(directory.root.resolve(draft).exists())
        val original = requireNotNull(BitmapFactory.decodeFile(directory.root.resolve(saved).absolutePath))
        assertEquals(Color.MAGENTA, original.getPixel(1, 1))
    }

    @Test
    fun changingAReleasedCaptureDoesNotChangeTheSavedImageInCache() = runTest {
        val dataSource = ConditionBitmapsDataSource(StandardTestDispatcher(testScheduler), directory.root)
        val repository = BitmapRepositoryImpl(BitmapLRUCache(), dataSource)
        val image = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        val path = repository.createImageConditionBitmap(image)

        image.eraseColor(Color.CYAN)

        val loaded = requireNotNull(repository.getImageConditionBitmap(path, 3, 2))
        assertEquals(Color.MAGENTA, loaded.getPixel(1, 1))
    }

    @Test
    fun incompleteRawImageStaysAvailableForRetryWithoutPublishingAPng() = runTest {
        val pixelData = ByteArray(23)
        val source = directory.newFile("Condition_123").apply { writeBytes(pixelData) }
        val dataSource = ConditionBitmapsDataSource(StandardTestDispatcher(testScheduler), directory.root)
        val repository = BitmapRepositoryImpl(BitmapLRUCache(), dataSource)

        assertNull(repository.migrateImageConditionBitmap(source.name, 3, 2))
        assertArrayEquals(pixelData, source.readBytes())
        assertEquals(listOf(source), directory.root.listFiles()?.toList())
    }

    @Test
    fun migrationKeepsADifferentImageAtThePreferredFilename() = runTest {
        val raw = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888).let { bitmap ->
            bitmap.eraseColor(Color.MAGENTA)
            ByteBuffer.allocate(bitmap.byteCount).also(bitmap::copyPixelsToBuffer).apply { rewind() }
        }
        val source = directory.newFile("Condition_123").apply { writeBytes(raw.array()) }
        val existing = directory.newFile("Condition_${raw.hashCode()}.png")
        val unrelated = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        existing.outputStream().use { unrelated.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val dataSource = ConditionBitmapsDataSource(StandardTestDispatcher(testScheduler), directory.root)
        val repository = BitmapRepositoryImpl(BitmapLRUCache(), dataSource)

        val migrated = requireNotNull(repository.migrateImageConditionBitmap(source.name, 3, 2))

        assertNotEquals(existing.name, migrated)
        assertEquals(Color.CYAN, BitmapFactory.decodeFile(existing.absolutePath).getPixel(1, 1))
        assertEquals(Color.MAGENTA, BitmapFactory.decodeFile(directory.root.resolve(migrated).absolutePath).getPixel(1, 1))
        assertEquals(migrated, repository.migrateImageConditionBitmap(source.name, 3, 2))
        assertEquals(setOf(source.name, existing.name, migrated), directory.root.list()?.toSet())
    }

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
