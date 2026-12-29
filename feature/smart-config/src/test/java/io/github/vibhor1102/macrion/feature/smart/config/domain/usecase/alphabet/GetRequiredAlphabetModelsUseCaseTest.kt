/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.alphabet

import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.OCRModelsRepository
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.domain.OCRRecognitionModel
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.domain.OCRModelState
import io.github.vibhor1102.macrion.core.domain.IRepository

import io.mockk.every
import io.mockk.mockk

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GetRequiredAlphabetModelsUseCaseTest {

    private val mockRepository: IRepository = mockk()
    private val mockOcrModelsRepository: OCRModelsRepository = mockk()

    private lateinit var useCase: GetRequiredAlphabetModelsUseCase

    @Before
    fun setUp() {
        useCase = GetRequiredAlphabetModelsUseCase(mockRepository, mockOcrModelsRepository)
    }

    @Test
    fun `no events emits empty list`() = runTest {
        mockAlphabets(emptySet())
        mockAvailableModels(setOf(recognitionModel(OCRAlphabet.LATIN)))

        val result = useCase(SCENARIO_ID).first()

        assertTrue(result.isEmpty())
    }

    @Test
    fun `events with no text conditions emits empty list`() = runTest {
        mockAlphabets(emptySet())
        mockAvailableModels(setOf(recognitionModel(OCRAlphabet.LATIN)))

        val result = useCase(SCENARIO_ID).first()

        assertTrue(result.isEmpty())
    }

    @Test
    fun `single text condition returns its matching model`() = runTest {
        mockAlphabets(setOf(OCRAlphabet.LATIN))
        val latinModel = recognitionModel(OCRAlphabet.LATIN)
        mockAvailableModels(setOf(latinModel, recognitionModel(OCRAlphabet.ARABIC)))

        val result = useCase(SCENARIO_ID).first()

        assertEquals(listOf(latinModel), result)
    }

    @Test
    fun `text conditions across multiple events returns all matching models`() = runTest {
        mockAlphabets(setOf(OCRAlphabet.LATIN, OCRAlphabet.ARABIC))
        val latinModel = recognitionModel(OCRAlphabet.LATIN)
        val arabicModel = recognitionModel(OCRAlphabet.ARABIC)
        mockAvailableModels(setOf(latinModel, arabicModel, recognitionModel(OCRAlphabet.JAPANESE)))

        val result = useCase(SCENARIO_ID).first()

        assertEquals(2, result.size)
        assertTrue(result.containsAll(listOf(latinModel, arabicModel)))
    }

    @Test
    fun `duplicate alphabets across events are deduplicated`() = runTest {
        mockAlphabets(setOf(OCRAlphabet.LATIN))
        val latinModel = recognitionModel(OCRAlphabet.LATIN)
        mockAvailableModels(setOf(latinModel))

        val result = useCase(SCENARIO_ID).first()

        assertEquals(listOf(latinModel), result)
    }

    @Test
    fun `duplicate alphabets within same event are deduplicated`() = runTest {
        mockAlphabets(setOf(OCRAlphabet.LATIN))
        val latinModel = recognitionModel(OCRAlphabet.LATIN)
        mockAvailableModels(setOf(latinModel))

        val result = useCase(SCENARIO_ID).first()

        assertEquals(listOf(latinModel), result)
    }

    @Test
    fun `text condition with no matching model in repository is skipped`() = runTest {
        mockAlphabets(setOf(OCRAlphabet.JAPANESE))
        mockAvailableModels(setOf(recognitionModel(OCRAlphabet.LATIN)))

        val result = useCase(SCENARIO_ID).first()

        assertTrue(result.isEmpty())
    }

    @Test
    fun `model state is preserved in result`() = runTest {
        mockAlphabets(setOf(OCRAlphabet.LATIN))
        val downloadingModel = recognitionModel(OCRAlphabet.LATIN, OCRModelState.Downloading(50))
        mockAvailableModels(setOf(downloadingModel))

        val result = useCase(SCENARIO_ID).first()

        assertEquals(listOf(downloadingModel), result)
    }

    @Test
    fun `mixed condition types only includes text alphabets`() = runTest {
        mockAlphabets(setOf(OCRAlphabet.ARABIC))
        val arabicModel = recognitionModel(OCRAlphabet.ARABIC)
        mockAvailableModels(setOf(arabicModel, recognitionModel(OCRAlphabet.LATIN)))

        val result = useCase(SCENARIO_ID).first()

        assertEquals(listOf(arabicModel), result)
    }

    // region helpers

    private fun mockAlphabets(alphabets: Set<OCRAlphabet>) {
        every { mockRepository.observeScenarioOCRAlphabets(SCENARIO_ID) } returns flowOf(alphabets)
    }

    private fun mockAvailableModels(models: Set<OCRRecognitionModel>) {
        every { mockOcrModelsRepository.recognitionModels } returns flowOf(models)
    }

    private fun recognitionModel(
        alphabet: OCRAlphabet,
        state: OCRModelState = OCRModelState.Installed("path/$alphabet"),
    ): OCRRecognitionModel = OCRRecognitionModel(state = state, alphabet = alphabet)

    // endregion

    private companion object {
        const val SCENARIO_ID = 1L
    }
}
