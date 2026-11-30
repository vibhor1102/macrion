package io.github.vibhor1102.macrion.feature.backup.data.base

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

import java.io.IOException

class StagedImportFilesTests {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun onlyReferencedFilesAreCommitted() {
        val staging = temporaryFolder.newFolder("staging")
        val destination = temporaryFolder.newFolder("destination")
        staging.resolve("used.png").writeBytes(byteArrayOf(1, 2, 3))
        staging.resolve("unused.png").writeBytes(byteArrayOf(4, 5, 6))

        commitStagedFiles(staging, destination, listOf("used.png"))

        assertArrayEquals(byteArrayOf(1, 2, 3), destination.resolve("used.png").readBytes())
        assertFalse(destination.resolve("unused.png").exists())
    }

    @Test
    fun identicalExistingFileIsAccepted() {
        val staging = temporaryFolder.newFolder("staging")
        val destination = temporaryFolder.newFolder("destination")
        val contents = ByteArray(DEFAULT_BUFFER_SIZE * 2 + 1) { index -> index.toByte() }
        staging.resolve("shared.png").writeBytes(contents)
        destination.resolve("shared.png").writeBytes(contents)

        val publication = commitStagedFiles(staging, destination, listOf("shared.png"))

        assertEquals(emptyList<String>(), publication.createdPaths)
        assertArrayEquals(contents, destination.resolve("shared.png").readBytes())
    }

    @Test
    fun conflictingExistingFileIsPreservedAndImportedFileIsRenamed() {
        val staging = temporaryFolder.newFolder("staging")
        val destination = temporaryFolder.newFolder("destination")
        val original = ByteArray(DEFAULT_BUFFER_SIZE * 2 + 1)
        val changed = original.copyOf().apply { this[lastIndex] = 1 }
        staging.resolve("conflict.png").writeBytes(changed)
        destination.resolve("conflict.png").writeBytes(original)

        val publication = commitStagedFiles(staging, destination, listOf("conflict.png"))

        assertArrayEquals(original, destination.resolve("conflict.png").readBytes())
        assertArrayEquals(changed, destination.resolve(publication.renamedPaths.getValue("conflict.png")).readBytes())
    }

    @Test(expected = IOException::class)
    fun missingStagedFileRollsBackOnlyNewFiles() {
        val staging = temporaryFolder.newFolder("staging")
        val destination = temporaryFolder.newFolder("destination")
        staging.resolve("already-used.png").writeBytes(byteArrayOf(1))
        destination.resolve("already-used.png").writeBytes(byteArrayOf(2))

        try {
            commitStagedFiles(staging, destination, listOf("already-used.png", "missing.png"))
        } finally {
            assertEquals(listOf("already-used.png"), destination.listFiles()?.map { it.name })
            assertArrayEquals(byteArrayOf(2), destination.resolve("already-used.png").readBytes())
        }
    }

    @Test
    fun cancellationAfterPublishingAnImageRollsBackTheNewFileAndKeepsReusedImages() {
        val staging = temporaryFolder.newFolder("staging")
        val destination = temporaryFolder.newFolder("destination")
        val original = byteArrayOf(9)
        staging.resolve("shared.png").writeBytes(original)
        destination.resolve("shared.png").writeBytes(original)
        staging.resolve("copied.png").writeBytes(byteArrayOf(2))
        staging.resolve("remaining.png").writeBytes(byteArrayOf(3))
        val job = Job()
        val paths = listOf("shared.png", "copied.png", "remaining.png")
        val cancellablePaths = object : Collection<String> by paths {
            override fun iterator(): Iterator<String> {
                val iterator = paths.iterator()
                return object : Iterator<String> by iterator {
                    override fun next(): String = iterator.next().also { path ->
                        if (path == "remaining.png") {
                            assertTrue(destination.resolve("copied.png").exists())
                            job.cancel()
                        }
                    }
                }
            }
        }

        assertThrows(CancellationException::class.java) {
            commitStagedFiles(staging, destination, cancellablePaths, job)
        }

        assertEquals(listOf("shared.png"), destination.list()?.toList())
        assertArrayEquals(original, destination.resolve("shared.png").readBytes())
    }

    @Test(expected = IOException::class)
    fun pathOutsideStagingDirectoryIsRejected() {
        val staging = temporaryFolder.newFolder("staging")
        val destination = temporaryFolder.newFolder("destination")

        commitStagedFiles(staging, destination, listOf("../outside.png"))
    }
}
