/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.OCRModelsRepository
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRAlphabet
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRModel
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRModelState
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenProofOcrModelsTest {
    @Test
    fun `installed snapshots produce exact native alphabet keys without path shortcuts`() = runBlocking {
        val required = linkedSetOf(OCRAlphabet.LATIN, OCRAlphabet.ARABIC, OCRAlphabet.CYRILLIC)
        val repository = FakeRepository(recognition = required.associateWith { installedRecognition(it) })

        val models = prepareScreenProofOcrModels(repository, required)

        assertEquals("/models/detection", models.detectionPath)
        assertEquals(mapOf(
            "LATIN" to "/models/LATIN",
            "ARABIC" to "/models/ARABIC",
            "CYRILLIC" to "/models/CYRILLIC",
        ), models.recognitionPaths)
        assertEquals(1, repository.detectionLookups.get())
        assertEquals(required.toList(), repository.recognitionLookups.toList())
        repository.assertReadOnly()
    }

    @Test
    fun `empty alphabet requirements fail before repository access`() = runBlocking {
        val repository = FakeRepository()

        try {
            prepareScreenProofOcrModels(repository, emptySet())
            throw AssertionError("Empty OCR requirements must fail")
        } catch (_: IllegalArgumentException) {
            assertEquals(0, repository.detectionLookups.get())
            assertTrue(repository.recognitionLookups.isEmpty())
            repository.assertReadOnly()
        }
    }

    @Test
    fun `unavailable detection snapshots fail before alphabet lookup`() = runBlocking {
        val detections = listOf(
            null,
            OCRModel.Detection(OCRModelState.Downloadable),
            OCRModel.Detection(OCRModelState.Downloading(50)),
            OCRModel.Detection(OCRModelState.Installed("")),
            OCRModel.Detection(OCRModelState.Installed(" \t")),
        )
        detections.forEach { detection ->
            val repository = FakeRepository(detection = detection)

            val error = assertUnavailable(repository, setOf(OCRAlphabet.LATIN))

            assertTrue(error.message.orEmpty().contains("detection", ignoreCase = true))
            assertTrue(repository.recognitionLookups.isEmpty())
            repository.assertReadOnly()
        }
    }

    @Test
    fun `missing downloading and blank recognition snapshots fail without download`() = runBlocking {
        val unavailable = listOf(
            null,
            OCRModel.Recognition(OCRModelState.Downloadable, OCRAlphabet.ARABIC),
            OCRModel.Recognition(OCRModelState.Downloading(50), OCRAlphabet.ARABIC),
            installedRecognition(OCRAlphabet.ARABIC, ""),
            installedRecognition(OCRAlphabet.ARABIC, " \t"),
        )
        unavailable.forEach { recognition ->
            val repository = FakeRepository(recognition = mapOf(OCRAlphabet.ARABIC to recognition))

            val error = assertUnavailable(repository, linkedSetOf(OCRAlphabet.ARABIC, OCRAlphabet.LATIN))

            assertTrue(error.message.orEmpty().contains(OCRAlphabet.ARABIC.name))
            assertEquals(listOf(OCRAlphabet.ARABIC), repository.recognitionLookups.toList())
            repository.assertReadOnly()
        }
    }

    @Test
    fun `recognition snapshots must identify the requested alphabet`() = runBlocking {
        val repository = FakeRepository(recognition = mapOf(
            OCRAlphabet.LATIN to installedRecognition(OCRAlphabet.ARABIC),
        ))

        val error = assertUnavailable(repository, setOf(OCRAlphabet.LATIN))

        assertTrue(error.message.orEmpty().contains(OCRAlphabet.LATIN.name))
        repository.assertReadOnly()
    }

    @Test
    fun `canceling suspended detection readiness prevents alphabet lookup after shared work completes`() = runBlocking {
        withTimeout(5_000) {
            val entered = CompletableDeferred<Unit>()
            val readiness = CompletableDeferred<Unit>()
            val repository = FakeRepository(onDetectionLookup = {
                // Shared extraction can finish after its waiting run has been canceled.
                withContext(NonCancellable) {
                    entered.complete(Unit)
                    readiness.await()
                }
            })
            val preparation = launch {
                prepareScreenProofOcrModels(repository, setOf(OCRAlphabet.LATIN))
                throw AssertionError("Canceled readiness must not return models")
            }
            try {
                entered.await()
                preparation.cancel()
                readiness.complete(Unit)
                preparation.join()

                assertTrue(preparation.isCancelled)
                assertFalse(readiness.isCancelled)
                assertTrue(repository.recognitionLookups.isEmpty())
                repository.assertReadOnly()
            } finally {
                readiness.complete(Unit)
                preparation.cancelAndJoin()
            }
        }
    }

    @Test
    fun `canceling suspended recognition readiness prevents lookup of subsequent alphabets`() = runBlocking {
        withTimeout(5_000) {
            val entered = CompletableDeferred<Unit>()
            val readiness = CompletableDeferred<Unit>()
            val required = linkedSetOf(OCRAlphabet.LATIN, OCRAlphabet.ARABIC)
            val repository = FakeRepository(
                recognition = required.associateWith { installedRecognition(it) },
                onRecognitionLookup = { alphabet ->
                    if (alphabet == OCRAlphabet.LATIN) withContext(NonCancellable) {
                        entered.complete(Unit)
                        readiness.await()
                    }
                },
            )
            val preparation = launch {
                prepareScreenProofOcrModels(repository, required)
                throw AssertionError("Canceled readiness must not return models")
            }
            try {
                entered.await()
                preparation.cancel()
                readiness.complete(Unit)
                preparation.join()

                assertTrue(preparation.isCancelled)
                assertFalse(readiness.isCancelled)
                assertEquals(listOf(OCRAlphabet.LATIN), repository.recognitionLookups.toList())
                repository.assertReadOnly()
            } finally {
                readiness.complete(Unit)
                preparation.cancelAndJoin()
            }
        }
    }

    private suspend fun assertUnavailable(
        repository: OCRModelsRepository,
        required: Set<OCRAlphabet>,
    ): IllegalStateException = try {
        prepareScreenProofOcrModels(repository, required)
        throw AssertionError("Unavailable OCR models must fail preparation")
    } catch (error: IllegalStateException) {
        error
    }

    private class FakeRepository(
        val detection: OCRModel.Detection? = OCRModel.Detection(OCRModelState.Installed("/models/detection")),
        val recognition: Map<OCRAlphabet, OCRModel.Recognition?> = mapOf(
            OCRAlphabet.LATIN to installedRecognition(OCRAlphabet.LATIN),
        ),
        val onDetectionLookup: suspend () -> Unit = {},
        val onRecognitionLookup: suspend (OCRAlphabet) -> Unit = {},
    ) : OCRModelsRepository {
        override val recognitionModels: Flow<Set<OCRModel.Recognition>> = emptyFlow()
        val detectionLookups = AtomicInteger()
        val recognitionLookups = ConcurrentLinkedQueue<OCRAlphabet>()
        private val pathLookups = AtomicInteger()
        private val downloads = AtomicInteger()
        private val refreshes = AtomicInteger()

        override fun refreshOcrModels() { refreshes.incrementAndGet() }

        override suspend fun getDetectionModel(): OCRModel.Detection? {
            detectionLookups.incrementAndGet()
            onDetectionLookup()
            return detection
        }

        override suspend fun getRecognitionModel(alphabet: OCRAlphabet): OCRModel.Recognition? {
            recognitionLookups.add(alphabet)
            onRecognitionLookup(alphabet)
            return recognition[alphabet]
        }

        override suspend fun getRecognitionModelPath(alphabet: OCRAlphabet): String {
            pathLookups.incrementAndGet()
            return "/unvalidated/${alphabet.name}"
        }

        override suspend fun downloadRecognitionModel(alphabet: OCRAlphabet) { downloads.incrementAndGet() }

        fun assertReadOnly() {
            assertEquals(0, pathLookups.get())
            assertEquals(0, downloads.get())
            assertEquals(0, refreshes.get())
        }
    }

    companion object {
        private fun installedRecognition(
            alphabet: OCRAlphabet,
            path: String = "/models/${alphabet.name}",
        ) = OCRModel.Recognition(OCRModelState.Installed(path), alphabet)
    }
}
