/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.code.smart.detectionmodels.text

import android.app.Application
import android.content.Context
import android.content.res.AssetManager
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.data.OCRModelLocalDataSource
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.data.RecognitionModelsRemoteDataSource
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRAlphabet
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRModelState
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OCRModelsReadinessTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun `every repository getter waits until all bundled model writes finish`() = runTest {
        val io = QueuedIoDispatcher()
        var assertWaiting: (() -> Unit)? = null
        val fixture = fixture(io, beforeRead = { asset ->
            if (asset.endsWith("dict.txt")) {
                // The old exists-only readiness check would accept this empty, newly opened file.
                assertTrue(File(fixtureRoot, asset).exists())
                assertWaiting?.invoke()
            }
        })
        val detection = async(start = CoroutineStart.UNDISPATCHED) { fixture.repository.getDetectionModel() }
        val recognition = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.repository.getRecognitionModel(OCRAlphabet.LATIN)
        }
        val path = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.repository.getRecognitionModelPath(OCRAlphabet.LATIN)
        }
        assertWaiting = {
            assertFalse(detection.isCompleted)
            assertFalse(recognition.isCompleted)
            assertFalse(path.isCompleted)
        }
        checkNotNull(assertWaiting).invoke()

        io.drain()
        runCurrent()

        assertEquals(File(fixture.root, "models/text/detect").path,
            (detection.await()?.state as OCRModelState.Installed).path)
        assertEquals(File(fixture.root, "models/text/recognize/latin").path,
            (recognition.await().state as OCRModelState.Installed).path)
        assertEquals(File(fixture.root, "models/text/recognize/latin").path, path.await())
        fixture.assets.forEach { (asset, contents) ->
            assertEquals(contents, File(fixture.root, asset).readText())
        }
    }

    @Test
    fun `cancelling a getter leaves shared extraction available to later runs`() = runTest {
        val io = QueuedIoDispatcher()
        val fixture = fixture(io)
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { fixture.repository.getDetectionModel() }
        cancelled.cancel()
        runCurrent()
        assertTrue(cancelled.isCancelled)

        io.drain()
        runCurrent()

        assertTrue(fixture.repository.getDetectionModel()?.state is OCRModelState.Installed)
        assertTrue(fixture.repository.getRecognitionModel(OCRAlphabet.LATIN).state is OCRModelState.Installed)
        fixture.assets.forEach { (asset, contents) ->
            assertEquals(contents, File(fixture.root, asset).readText())
        }
    }

    @Test
    fun `a collector started before extraction receives installed files without another refresh`() = runTest {
        val io = QueuedIoDispatcher()
        val fixture = fixture(io)
        val observed = mutableListOf<Map<OCRAlphabet, String>>()
        val collection = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            fixture.local.recognitionModelsFiles.collect { observed.add(it) }
        }
        runCurrent()
        // Run the collector's IO work before the source's queued extraction.
        io.runLast()
        runCurrent()
        assertEquals(listOf(emptyMap<OCRAlphabet, String>()), observed)

        io.drain()
        runCurrent()

        assertEquals(File(fixture.root, "models/text/recognize/latin").path, observed.last()[OCRAlphabet.LATIN])
        collection.cancel()
        io.drain()
    }

    @Test
    fun `failed extraction completes readiness and reports absent models`() = runTest {
        val io = QueuedIoDispatcher()
        val fixture = fixture(io, failExtraction = true)
        val detection = async(start = CoroutineStart.UNDISPATCHED) { fixture.repository.getDetectionModel() }
        io.drain()
        runCurrent()

        assertNull(detection.await())
        assertEquals(OCRModelState.Downloadable, fixture.repository.getRecognitionModel(OCRAlphabet.LATIN).state)
        assertNull(fixture.repository.getRecognitionModelPath(OCRAlphabet.LATIN))
    }

    private lateinit var fixtureRoot: File

    private fun fixture(
        io: CoroutineDispatcher,
        failExtraction: Boolean = false,
        beforeRead: (String) -> Unit = {},
    ): Fixture {
        val root = temporaryFolder.newFolder().also { fixtureRoot = it }
        val assetContents = linkedMapOf(
            "models/text/detect/det.ncnn.param" to "complete-detection-parameters",
            "models/text/detect/det.ncnn.bin" to "complete-detection-weights",
            "models/text/recognize/latin/rec.ncnn.param" to "complete-latin-parameters",
            "models/text/recognize/latin/rec.ncnn.bin" to "complete-latin-weights",
            "models/text/recognize/latin/dict.txt" to "complete-latin-dictionary",
        )
        val assets = mock<AssetManager>()
        whenever(assets.list(any())).thenAnswer { invocation ->
            val directory = invocation.getArgument<String>(0)
            assetContents.keys.filter { it.substringBeforeLast('/') == directory }
                .map { it.substringAfterLast('/') }.toTypedArray()
        }
        whenever(assets.open(any())).thenAnswer { invocation ->
            if (failExtraction) throw IOException("Test asset cannot be read")
            val path = invocation.getArgument<String>(0)
            object : ByteArrayInputStream(assetContents.getValue(path).toByteArray()) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    beforeRead(path)
                    return super.read(buffer, offset, length)
                }
            }
        }
        val context = mock<Context>()
        whenever(context.filesDir).thenReturn(root)
        whenever(context.assets).thenReturn(assets)
        val local = OCRModelLocalDataSource(io, context)
        val remote = object : RecognitionModelsRemoteDataSource {
            override val currentlyDownloading = MutableStateFlow<Map<OCRAlphabet, Int>>(emptyMap())
            override suspend fun downloadRecognitionModel(alphabet: OCRAlphabet, onSuccess: () -> Unit) {
                error("Readiness must not download recognition models")
            }
        }
        return Fixture(root, assetContents, local, OCRModelsRepositoryImpl(local, remote))
    }

    private data class Fixture(
        val root: File,
        val assets: Map<String, String>,
        val local: OCRModelLocalDataSource,
        val repository: OCRModelsRepositoryImpl,
    )

    /** Makes the extraction and collector order explicit without sleeping or blocking a real IO thread. */
    private class QueuedIoDispatcher : CoroutineDispatcher() {
        private val queued = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queued.addLast(block) }
        fun runLast() { queued.removeLast().run() }
        fun drain() {
            var count = 0
            while (queued.isNotEmpty()) {
                check(++count <= 100) { "Test IO did not settle" }
                queued.removeFirst().run()
            }
        }
    }
}
