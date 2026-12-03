/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.core.bitmaps

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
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
import kotlin.coroutines.CoroutineContext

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
    fun recyclingAnImmutableInputDoesNotInvalidateTheSavedImage() = runTest {
        val dataSource = ConditionBitmapsDataSource(StandardTestDispatcher(testScheduler), directory.root)
        val repository = BitmapRepositoryImpl(BitmapLRUCache(), dataSource)
        val source = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        val input = requireNotNull(source.copy(Bitmap.Config.ARGB_8888, false))
        source.recycle()
        val path = repository.createImageConditionBitmap(input)

        input.recycle()

        val loaded = requireNotNull(repository.getImageConditionBitmap(path, 3, 2))
        assertFalse(loaded.isRecycled)
        assertEquals(Color.MAGENTA, loaded.getPixel(1, 1))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellationBeforeTheCallerReceivesThePathReclaimsTheFile() = runTest {
        val dataSource = ConditionBitmapsDataSource(StandardTestDispatcher(testScheduler), directory.root)
        val continuations = ArrayDeque<Runnable>()
        val caller = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                continuations.addLast(block)
            }
        }
        val input = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888)
        val saving = async(caller, start = CoroutineStart.UNDISPATCHED) { dataSource.createConditionBitmap(input) }

        runCurrent()
        assertEquals(1, directory.root.listFiles().orEmpty().size)
        saving.cancel()

        continuations.removeFirst().run()
        runCurrent()
        continuations.removeFirst().run()
        saving.join()

        assertTrue(saving.isCancelled)
        assertTrue(directory.root.listFiles().orEmpty().isEmpty())
        input.recycle()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellationBeforeConversionHandoffReclaimsOnlyThePublishedPng() = runTest {
        val source = directory.newFile("Condition_123").apply { writeBytes(ByteArray(24)) }
        val dataSource = ConditionBitmapsDataSource(StandardTestDispatcher(testScheduler), directory.root)
        val continuations = ArrayDeque<Runnable>()
        val caller = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                continuations.addLast(block)
            }
        }
        val conversion = async(caller, start = CoroutineStart.UNDISPATCHED) {
            dataSource.migrateLegacyBitmap(source.name, 3, 2)
        }

        runCurrent()
        assertEquals(2, directory.root.listFiles().orEmpty().size)
        conversion.cancel()
        continuations.removeFirst().run()
        runCurrent()
        continuations.removeFirst().run()
        conversion.join()

        assertTrue(conversion.isCancelled)
        assertEquals(listOf(source), directory.root.listFiles()?.toList())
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

        assertNotEquals(existing.name, migrated.path)
        assertTrue(migrated.wasCreated)
        assertEquals(Color.CYAN, BitmapFactory.decodeFile(existing.absolutePath).getPixel(1, 1))
        assertEquals(Color.MAGENTA, BitmapFactory.decodeFile(directory.root.resolve(migrated.path).absolutePath).getPixel(1, 1))
        assertEquals(migrated.copy(wasCreated = false), repository.migrateImageConditionBitmap(source.name, 3, 2))
        assertEquals(setOf(source.name, existing.name, migrated.path), directory.root.list()?.toSet())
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

        val publication = requireNotNull(repository.migrateImageConditionBitmap(source.name, 3, 2))
        assertTrue(publication.wasCreated)
        val png = requireNotNull(BitmapFactory.decodeFile(File(directory.root, publication.path).absolutePath))
        assertEquals(3, png.width)
        assertEquals(2, png.height)
        assertEquals(Color.MAGENTA, png.getPixel(1, 1))
        assertArrayEquals(pixelData, source.readBytes())
        assertEquals(publication.copy(wasCreated = false), repository.migrateImageConditionBitmap(source.name, 3, 2))
    }
}
