package com.buzbuz.gradle.sourcedl

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipOutputStream

class SourceArchiveTest {
    @get:Rule
    val directory = TemporaryFolder()

    @Test
    fun sameVersionExtractionRepairsMissingSourcesAndRemovesStaleOutputs() {
        val archive = directory.newFile("source.zip")
        val destination = directory.newFolder("generated")
        archive.writeZip(
            "project-1/include/native.h" to "first",
            "project-1/include/old.h" to "old",
        )

        extractSourceZip(archive, destination, "1", emptyList(), emptyMap())
        destination.resolve("include/native.h").delete()
        archive.writeZip("project-1/include/native.h" to "second")
        extractSourceZip(archive, destination, "1", emptyList(), emptyMap())

        assertEquals("second", destination.resolve("include/native.h").readText())
        assertEquals("1", destination.resolve("version.txt").readText())
        assertFalse(destination.resolve("include/old.h").exists())
    }

    @Test
    fun extractionAppliesFiltersAndFolderMapping() {
        val archive = directory.newFile("source.zip")
        val destination = directory.root.resolve("generated")
        archive.writeZip(
            "project-1/include/native.h" to "header",
            "project-1/include/sub/include/nested.h" to "nested header",
            "project-1/docs/readme.md" to "documentation",
        )

        extractSourceZip(archive, destination, "1", listOf(Regex("include/.*")), mapOf("include/" to "headers/"))

        assertEquals("header", destination.resolve("headers/native.h").readText())
        assertEquals("nested header", destination.resolve("headers/sub/include/nested.h").readText())
        assertFalse(destination.resolve("docs").exists())
        assertFalse(destination.resolve("include").exists())
    }

    @Test
    fun aFailedPublicationRestoresThePreviousSourceTree() {
        val destination = directory.newFolder("generated")
        destination.resolve("native.h").writeText("previous")

        assertThrows(java.nio.file.NoSuchFileException::class.java) {
            publishSourceTree(directory.root.resolve("missing-staging").toPath(), destination.toPath())
        }

        assertEquals("previous", destination.resolve("native.h").readText())
        assertEquals(listOf("generated"), directory.root.list().orEmpty().toList())
    }

    @Test
    fun mappedFilesCannotOverwriteEachOther() {
        val archive = directory.newFile("source.zip")
        val destination = directory.newFolder("generated")
        destination.resolve("native.h").writeText("previous")
        archive.writeZip("project-1/include/native.h" to "first", "project-1/headers/native.h" to "second")

        assertThrows(java.nio.file.FileAlreadyExistsException::class.java) {
            extractSourceZip(archive, destination, "1", emptyList(), mapOf("include/" to "headers/"))
        }

        assertEquals("previous", destination.resolve("native.h").readText())
    }

    @Test
    fun unreadableExtractionPreservesPreviousSourcesAndRemovesStaging() {
        val archive = directory.newFile("source.zip").apply { writeText("interrupted download") }
        val destination = directory.newFolder("generated")
        destination.resolve("native.h").writeText("previous")

        assertThrows(ZipException::class.java) {
            extractSourceZip(archive, destination, "1", emptyList(), emptyMap())
        }

        assertEquals("previous", destination.resolve("native.h").readText())
        assertEquals(setOf("source.zip", "generated"), directory.root.list().orEmpty().toSet())
    }

    @Test
    fun damagedEntryDoesNotReplaceThePreviousSourceTree() {
        val contents = "replacement header".toByteArray()
        val archive = directory.newFile("source.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("project-2/native.h").apply {
                method = ZipEntry.STORED
                size = contents.size.toLong()
                crc = CRC32().apply { update(contents) }.value
            })
            zip.write(contents)
            zip.closeEntry()
        }
        val bytes = archive.readBytes()
        val start = (0..(bytes.size - contents.size)).first { offset ->
            contents.indices.all { index -> bytes[offset + index] == contents[index] }
        }
        bytes[start] = (bytes[start].toInt() xor 1).toByte()
        archive.writeBytes(bytes)
        val destination = directory.newFolder("generated")
        destination.resolve("native.h").writeText("previous")

        val error = assertThrows(ZipException::class.java) {
            extractSourceZip(archive, destination, "2", emptyList(), emptyMap())
        }

        assertEquals("Corrupt source archive entry: project-2/native.h", error.message)
        assertEquals("previous", destination.resolve("native.h").readText())
        assertEquals(setOf("source.zip", "generated"), directory.root.list().orEmpty().toSet())
    }

    @Test
    fun unreadableDownloadPreservesThePreviousArchive() {
        val destination = directory.newFile("source.zip").apply {
            writeZip("project-1/native.h" to "previous")
        }
        val contents = destination.readBytes().toList()

        assertThrows(ZipException::class.java) {
            publishDownloadedZip(destination) { "interrupted download".byteInputStream() }
        }

        assertEquals(contents, destination.readBytes().toList())
        assertEquals(listOf("source.zip"), directory.root.list().orEmpty().toList())

        val replacement = directory.newFile("replacement.zip").apply {
            writeZip("project-2/native.h" to "updated")
        }
        publishDownloadedZip(destination, replacement::inputStream)
        assertEquals(replacement.readBytes().toList(), destination.readBytes().toList())
    }

    @Test
    fun cachedZipIsReusedAndCorruptCacheIsIgnoredAndDeleted() {
        val gradleHome = directory.newFolder("gradle-home")
        val cacheFile = sharedSourceArchiveCacheFile(gradleHome, "opencv", "opencv", "4.12.0")
        val destination = directory.root.resolve("downloaded/opencv-4.12.0.zip")

        cacheFile.parentFile.mkdirs()
        cacheFile.writeZip("opencv-4.12.0/CMakeLists.txt" to "cmake_minimum_required(VERSION 3.22)")
        assertTrue(tryReuseCachedZip(cacheFile, destination))
        assertTrue(destination.isFile)
        assertEquals(cacheFile.readBytes().toList(), destination.readBytes().toList())

        destination.delete()
        cacheFile.writeText("corrupt zip bytes")
        assertFalse(tryReuseCachedZip(cacheFile, destination))
        assertFalse(cacheFile.exists())
        assertFalse(destination.exists())
    }

    @Test
    fun gradleTracksSourceArchiveContentsAndReusesTheConfigurationCache() {
        val project = directory.newFolder("project")
        project.resolve("settings.gradle").writeText("rootProject.name = 'source-fixture'")
        project.resolve("build.gradle").writeText(
            """
            plugins { id 'com.buzbuz.gradle.build.sourcedl' }

            sourceDownload {
                projects {
                    register('fixture') {
                        projectAccount = 'unused'
                        projectName = 'fixture'
                        projectVersion = '1'
                        unzipPath = file('generated')
                        requiredForTask = 'configureCMakeRelease'
                    }
                }
            }

            tasks.register('configureCMakeReleaseFixture')
            tasks.withType(com.buzbuz.gradle.sourcedl.DownloadZipTask).configureEach { enabled = false }
            """.trimIndent(),
        )

        val archive = project.resolve("build/intermediates/sourceDownload/downloadZip/fixture-1.zip")
        archive.parentFile.mkdirs()
        archive.writeZip("fixture-1/include/native.h" to "first")

        val runner = GradleRunner.create()
            .withProjectDir(project)
            .withPluginClasspath()
            .withArguments("configureCMakeReleaseFixture", "--offline", "--configuration-cache", "--max-workers=1")

        assertEquals(TaskOutcome.SUCCESS, runner.build().task(":extractZipFixture")?.outcome)
        val unchanged = runner.build()
        assertEquals(TaskOutcome.UP_TO_DATE, unchanged.task(":extractZipFixture")?.outcome)
        assertTrue(unchanged.output, unchanged.output.contains("Reusing configuration cache."))

        archive.writeZip("fixture-1/include/native.h" to "replacement")
        assertEquals(TaskOutcome.SUCCESS, runner.build().task(":extractZipFixture")?.outcome)
        assertEquals("replacement", project.resolve("generated/include/native.h").readText())
    }

    private fun File.writeZip(vararg entries: Pair<String, String>) {
        ZipOutputStream(outputStream()).use { zip ->
            for ((name, contents) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(contents.toByteArray())
                zip.closeEntry()
            }
        }
    }
}
