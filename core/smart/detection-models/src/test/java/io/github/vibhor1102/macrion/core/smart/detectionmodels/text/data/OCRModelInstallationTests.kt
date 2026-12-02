/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.detectionmodels.text.data

import android.content.Context
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.EmptyCoroutineContext

class OCRModelInstallationTests {
    @get:Rule
    val directory = TemporaryFolder()

    @Test
    fun incompleteExtractionKeepsThePreviousFilesAndRemovesStaging() {
        val model = directory.newFolder("arabic")
        val oldDictionary = model.resolve(OCR_RECOGNITION_MODEL_DICTIONARY_FILE)
        oldDictionary.writeText("old dictionary")

        assertThrows(IOException::class.java) {
            model.installModel(RECOGNITION_MODEL_FILES) { staging ->
                staging.resolve(OCR_RECOGNITION_MODEL_FILE).writeText("new model")
            }
        }

        assertEquals("old dictionary", oldDictionary.readText())
        assertFalse(model.resolve(OCR_RECOGNITION_MODEL_FILE).exists())
        assertEquals(listOf("arabic"), directory.root.list().orEmpty().toList())
    }

    @Test
    fun publishesTheWholeModelAndLeavesAnExistingInstallationInPlace() {
        val model = directory.root.resolve("arabic")
        model.installModel(RECOGNITION_MODEL_FILES) { staging ->
            for (name in RECOGNITION_MODEL_FILES) staging.resolve(name).writeText(name)
            assertFalse(model.exists())
        }
        model.installModel(RECOGNITION_MODEL_FILES) { fail("An installed model should be reused") }

        assertTrue(model.containsModel(RECOGNITION_MODEL_FILES))
        for (name in RECOGNITION_MODEL_FILES) assertEquals(name, model.resolve(name).readText())
        assertEquals(listOf("arabic"), directory.root.list().orEmpty().toList())
    }

    @Test
    fun retriesAnInterruptedModelWithAnEmptyFile() {
        val model = directory.newFolder("arabic")
        for (name in RECOGNITION_MODEL_FILES) model.resolve(name).writeText(name)
        model.resolve(OCR_RECOGNITION_MODEL_FILE).writeBytes(byteArrayOf())
        assertFalse(model.containsModel(RECOGNITION_MODEL_FILES))

        model.installModel(RECOGNITION_MODEL_FILES) { staging ->
            for (name in RECOGNITION_MODEL_FILES) staging.resolve(name).writeText("retried $name")
        }

        assertTrue(model.containsModel(RECOGNITION_MODEL_FILES))
        assertEquals("retried $OCR_RECOGNITION_MODEL_FILE", model.resolve(OCR_RECOGNITION_MODEL_FILE).readText())
    }

    @Test
    fun extractsARecognitionModelInsideAnArchiveFolder() {
        val archive = modelArchive(RECOGNITION_MODEL_FILES.map { "model/$it" })
        val model = directory.root.resolve("arabic")
        var progress = 0

        model.installModel(RECOGNITION_MODEL_FILES) { staging ->
            extractRecognitionModelArchive(archive, staging, EmptyCoroutineContext) { progress = it }
        }

        assertTrue(model.containsModel(RECOGNITION_MODEL_FILES))
        assertEquals("model/$OCR_RECOGNITION_MODEL_DICTIONARY_FILE", model.resolve(OCR_RECOGNITION_MODEL_DICTIONARY_FILE).readText())
        assertEquals(100, progress)
    }

    @Test
    fun duplicateRequiredFilesDoNotReplaceThePreviousModelDirectory() {
        val names = RECOGNITION_MODEL_FILES.map { "model/$it" } + "second/$OCR_RECOGNITION_MODEL_DICTIONARY_FILE"
        val archive = modelArchive(names)
        val model = directory.newFolder("arabic")
        val oldDictionary = model.resolve(OCR_RECOGNITION_MODEL_DICTIONARY_FILE).apply { writeText("old dictionary") }

        assertThrows(IOException::class.java) {
            model.installModel(RECOGNITION_MODEL_FILES) { staging ->
                extractRecognitionModelArchive(archive, staging, EmptyCoroutineContext) {}
            }
        }

        assertEquals("old dictionary", oldDictionary.readText())
        assertFalse(model.containsModel(RECOGNITION_MODEL_FILES))
    }

    private fun modelArchive(entryNames: List<String>): File = directory.newFile("recognition.zip").also { archive ->
        ZipOutputStream(archive.outputStream()).use { zip ->
            for (name in entryNames) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(name.toByteArray())
                zip.closeEntry()
            }
        }
    }

    @Test
    fun cancellationBeforeDownloadStartsClearsItsProgressEntry() = runTest {
        val context = mockk<Context>()
        every { context.filesDir } returns directory.root
        every { context.cacheDir } returns directory.root
        val source = DirectDownloadModelRemoteDataSource(context, StandardTestDispatcher(testScheduler))
        val alphabet = OCRAlphabet.ARABIC

        val download = launch(start = CoroutineStart.UNDISPATCHED) {
            source.downloadRecognitionModel(alphabet) { fail("Cancelled download completed") }
        }

        assertEquals(mapOf(alphabet to 0), source.currentlyDownloading.value)
        download.cancelAndJoin()
        assertTrue(source.currentlyDownloading.value.isEmpty())
        assertTrue(directory.root.list().orEmpty().isEmpty())
    }
}
