/*
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.core.advanced.project

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectImportLimits
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectImportResult
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectLoadResult
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class AdvancedProjectImporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createRepo(): AdvancedProjectRepository = AdvancedProjectRepository(
        projectsRoot = File(tempFolder.root, "files/advanced_projects"),
        logsRoot = File(tempFolder.root, "noBackup/advanced_logs"),
    )

    private fun createZipBytes(entries: List<Pair<String, ByteArray?>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((path, content) in entries) {
                zip.putNextEntry(ZipEntry(path))
                if (content != null) {
                    zip.write(content)
                }
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun pngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.GREEN)
        }
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
    }

    @Test
    fun `imports valid multi-file zip off main thread without executing and loads cleanly`() = runBlocking {
        val repo = createRepo()
        val recordedThreadNames = mutableListOf<String>()
        val workerExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "adv-import-worker")
        }
        try {
            val workerDispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                    workerExecutor.execute(block)
                }
            }
            val importer = AdvancedProjectImporter(
                repository = repo,
                tempDir = File(tempFolder.root, "cache"),
                ioDispatcher = workerDispatcher,
            )

            val sideEffectFile = File(tempFolder.root, "must_not_run.txt")
            val zipBytes = createZipBytes(
                listOf(
                    "project.json" to """{"name":"Imported Bot","entryPoint":"bot/entry.py"}""".toByteArray(),
                    "settings.json" to """{"delay": 0.25}""".toByteArray(),
                    "bot/" to null,
                    "helpers.py" to "VALUE = 42\n".toByteArray(),
                    "bot/entry.py" to "import pathlib\npathlib.Path('${sideEffectFile.absolutePath}').write_text('ran')\n".toByteArray(),
                    "templates/target.png" to pngBytes(),
                ),
            )
            val wrappedStream = object : FilterInputStream(ByteArrayInputStream(zipBytes)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    recordedThreadNames += Thread.currentThread().name
                    return super.read(b, off, len)
                }
            }

            val result = importer.importZipStream("zip_bot", wrappedStream)
            assertTrue("Expected Success but got $result", result is AdvancedProjectImportResult.Success)
            val success = result as AdvancedProjectImportResult.Success
            assertEquals("zip_bot", success.project.id)
            assertEquals("Imported Bot", success.project.name)
            assertEquals("bot/entry.py", success.project.entryPoint)
            assertEquals("""{"delay":0.25}""", success.project.settingsJson)
            assertEquals(3, success.importedFileCount)
            assertTrue(recordedThreadNames.isNotEmpty() && recordedThreadNames.all { it.startsWith("adv-import-worker") })
            assertFalse("Import must never execute script source", sideEffectFile.exists())

            val loaded = repo.loadForRun("zip_bot") as AdvancedProjectLoadResult.Success
            assertNotNull(loaded.templateProvider.loadTemplate("templates/target.png"))
            assertNotNull(loaded.templateProvider.loadTemplate("target"))
            assertTrue(File(loaded.project.projectDir, "helpers.py").isFile)
            assertFalse(File(loaded.project.projectDir, "project.json").exists())
            assertFalse(File(loaded.project.projectDir, "settings.json").exists())
        } finally {
            workerExecutor.shutdownNow()
        }
    }

    @Test
    fun `rejects unsafe paths duplicates partial reads and cap violations while preserving existing project`() = runBlocking {
        val repo = createRepo()
        val importer = AdvancedProjectImporter(
            repository = repo,
            tempDir = File(tempFolder.root, "cache"),
            ioDispatcher = Dispatchers.IO,
        )

        val baseline = repo.saveProject(
            id = "keep_me",
            name = "Baseline Bot",
            entryPoint = "main.py",
            files = mapOf("main.py" to "macro.log('baseline')".toByteArray()),
            settingsJson = """{"v":1}""",
        )
        File(baseline.dataDir, "state.txt").writeText("preserved")

        val validLargeZip = createZipBytes(
            listOf(
                "main.py" to "print('ok')".toByteArray(),
                "assets/blob.bin" to ByteArray(512) { 0x41 },
            ),
        )

        val badArchives = listOf(
            "empty" to ByteArray(0),
            "not zip" to "not a zip archive at all".toByteArray(),
            "truncated zip" to validLargeZip.copyOf(validLargeZip.size / 2),
            "missing entry point" to createZipBytes(listOf("helpers.py" to "x = 1".toByteArray())),
            "traversal" to createZipBytes(
                listOf(
                    "main.py" to "pass".toByteArray(),
                    "../evil.py" to "pass".toByteArray(),
                ),
            ),
            "backslash" to createZipBytes(
                listOf(
                    "main.py" to "pass".toByteArray(),
                    "sub\\file.py" to "pass".toByteArray(),
                ),
            ),
            "duplicate file" to createZipBytes(
                listOf(
                    "main.py" to "v1 = 1".toByteArray(),
                    "dup2.py" to "v2 = 2".toByteArray(),
                ),
            ).let { raw ->
                val text = raw.toString(Charsets.ISO_8859_1).replace("dup2.py", "main.py")
                text.toByteArray(Charsets.ISO_8859_1)
            },
            "file dir conflict" to createZipBytes(
                listOf(
                    "main.py" to "pass".toByteArray(),
                    "sub/" to null,
                    "sub" to "file".toByteArray(),
                ),
            ),
            "bad manifest json" to createZipBytes(
                listOf(
                    "project.json" to "{not-json".toByteArray(),
                    "main.py" to "pass".toByteArray(),
                ),
            ),
            "bad manifest entry type" to createZipBytes(
                listOf(
                    "project.json" to """{"entryPoint": 123}""".toByteArray(),
                    "main.py" to "pass".toByteArray(),
                ),
            ),
            "bad settings json" to createZipBytes(
                listOf(
                    "settings.json" to "[1,2,3]".toByteArray(),
                    "main.py" to "pass".toByteArray(),
                ),
            ),
        )

        for ((label, bytes) in badArchives) {
            val res = importer.importZipStream("keep_me", ByteArrayInputStream(bytes))
            assertTrue("Expected InvalidArchive for '$label', got $res", res is AdvancedProjectImportResult.InvalidArchive)
        }

        // Size & entry count limits reject oversized streams and inflated payloads.
        val overArchiveLimit = importer.importZipStream(
            "keep_me",
            ByteArrayInputStream(validLargeZip),
            limits = AdvancedProjectImportLimits(maxArchiveBytes = 64),
        )
        assertTrue(overArchiveLimit is AdvancedProjectImportResult.InvalidArchive)

        val overTotalBytes = importer.importZipStream(
            "keep_me",
            ByteArrayInputStream(validLargeZip),
            limits = AdvancedProjectImportLimits(maxTotalBytes = 128),
        )
        assertTrue(overTotalBytes is AdvancedProjectImportResult.InvalidArchive)

        val overFiles = importer.importZipStream(
            "keep_me",
            ByteArrayInputStream(validLargeZip),
            limits = AdvancedProjectImportLimits(maxFiles = 1),
        )
        assertTrue(overFiles is AdvancedProjectImportResult.InvalidArchive)

        // Prior project files, settings, and persisted dataDir survived all rejected imports intact.
        val stillIntact = repo.loadForRun("keep_me") as AdvancedProjectLoadResult.Success
        assertEquals("Baseline Bot", stillIntact.script.name)
        assertEquals("macro.log('baseline')", stillIntact.script.source)
        assertEquals("""{"v":1}""", stillIntact.script.settingsJson)
        assertEquals("preserved", File(stillIntact.project.dataDir, "state.txt").readText())
    }

    @Test
    fun `importZipFromUri handles file uri permission denials and missing streams`() = runBlocking {
        val repo = createRepo()
        val deniedUri = Uri.parse("content://org.example.provider/denied.zip")
        val missingUri = Uri.parse("content://org.example.provider/missing.zip")
        val httpUri = Uri.parse("https://example.com/bot.zip")

        val resolver = mockk<ContentResolver>()
        every { resolver.openInputStream(deniedUri) } throws SecurityException("No read grant")
        every { resolver.openInputStream(missingUri) } returns null

        val zipFile = File(tempFolder.root, "sample.zip").apply {
            writeBytes(createZipBytes(listOf("main.py" to "macro.log('from_file_uri')".toByteArray())))
        }
        val fileUri = Uri.fromFile(zipFile)
        every { resolver.openInputStream(fileUri) } answers { zipFile.inputStream() }

        val importer = AdvancedProjectImporter(
            repository = repo,
            tempDir = File(tempFolder.root, "cache"),
            contentResolverProvider = { resolver },
            ioDispatcher = Dispatchers.IO,
        )

        assertTrue(importer.importZipFromUri("u1", httpUri) is AdvancedProjectImportResult.InvalidArchive)
        assertTrue(importer.importZipFromUri("u1", deniedUri) is AdvancedProjectImportResult.PermissionDenied)
        assertTrue(importer.importZipFromUri("u1", missingUri) is AdvancedProjectImportResult.Failed)

        val ok = importer.importZipFromUri("u1", fileUri, name = "URI Bot")
        assertTrue(ok is AdvancedProjectImportResult.Success)
        val loaded = repo.loadForRun("u1") as AdvancedProjectLoadResult.Success
        assertEquals("URI Bot", loaded.script.name)
        assertEquals("macro.log('from_file_uri')", loaded.script.source)
    }

    @Test
    fun `cancelling import mid-stream closes input and preserves existing project and data`() = runBlocking {
        val repo = createRepo()
        val existing = repo.saveProject(
            id = "cancel_safe",
            name = "Original",
            entryPoint = "main.py",
            files = mapOf("main.py" to "macro.log('original')".toByteArray()),
        )
        File(existing.dataDir, "counter.txt").writeText("99")

        val importer = AdvancedProjectImporter(
            repository = repo,
            tempDir = File(tempFolder.root, "cache"),
            ioDispatcher = Dispatchers.IO,
        )

        val startedReading = CountDownLatch(1)
        val streamClosed = AtomicBoolean(false)
        val releaseBlock = CountDownLatch(1)
        val validBytes = createZipBytes(listOf("main.py" to "macro.log('new')".toByteArray()))
        val blockingStream = object : InputStream() {
            private var index = 0
            override fun read(): Int {
                val buf = ByteArray(1)
                val n = read(buf, 0, 1)
                return if (n == -1) -1 else buf[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (index == 0) {
                    b[off] = validBytes[index++]
                    return 1
                }
                startedReading.countDown()
                releaseBlock.await(2, TimeUnit.SECONDS)
                return if (index < validBytes.size) {
                    val count = minOf(len, validBytes.size - index)
                    System.arraycopy(validBytes, index, b, off, count)
                    index += count
                    count
                } else {
                    -1
                }
            }

            override fun close() {
                streamClosed.set(true)
            }
        }

        val cancellationObserved = CompletableDeferred<Boolean>()
        val job = launch(Dispatchers.Default) {
            try {
                importer.importZipStream("cancel_safe", blockingStream)
                cancellationObserved.complete(false)
            } catch (_: CancellationException) {
                cancellationObserved.complete(true)
            }
        }

        assertTrue(startedReading.await(2, TimeUnit.SECONDS))
        job.cancel()
        releaseBlock.countDown()
        job.join()

        assertTrue(cancellationObserved.await())
        assertTrue(streamClosed.get())

        val loaded = repo.loadForRun("cancel_safe") as AdvancedProjectLoadResult.Success
        assertEquals("Original", loaded.script.name)
        assertEquals("macro.log('original')", loaded.script.source)
        assertEquals("99", File(loaded.project.dataDir, "counter.txt").readText())
    }
}
