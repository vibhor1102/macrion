/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.core.processing.data

import android.os.Build
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.OCRModelsRepository
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.domain.OCRModel
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.domain.OCRModelState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class DetectionOcrModelsTests {

    private val detector = mockk<ImageDetector>()
    private val models = mockk<OCRModelsRepository>()

    @Test
    fun skipsLoadingWhenNoConditionNeedsOcr() = runTest {
        assertTrue(detector.loadRequiredOcrModels(models, listOf(event(mockk<ScreenCondition.Image>()))))
        verify(exactly = 0) { detector.loadTextDetectionModels(any(), any()) }
        coVerify(exactly = 0) { models.getDetectionModel() }
    }

    @Test
    fun loadsEachRequiredAlphabetOnceAndUsesLatinForNumbers() = runTest {
        val text = mockk<ScreenCondition.Text> { every { alphabet } returns OCRAlphabet.ARABIC }
        val paths = mapOf("ARABIC" to "/arabic", "LATIN" to "/latin")
        coEvery { models.getDetectionModel() } returns OCRModel.Detection(OCRModelState.Installed("/detect"))
        coEvery { models.getRecognitionModelPath(OCRAlphabet.ARABIC) } returns "/arabic"
        coEvery { models.getRecognitionModelPath(OCRAlphabet.LATIN) } returns "/latin"
        every { detector.loadTextDetectionModels("/detect", paths) } returns true

        val events = listOf(event(text), event(mockk<ScreenCondition.Number>(), text))
        assertTrue(detector.loadRequiredOcrModels(models, events))
        coVerify(exactly = 1) { models.getRecognitionModelPath(OCRAlphabet.ARABIC) }
        coVerify(exactly = 1) { models.getRecognitionModelPath(OCRAlphabet.LATIN) }
        verify(exactly = 1) { detector.loadTextDetectionModels("/detect", paths) }
    }

    @Test
    fun missingRecognitionModelPreventsLoadingPartialConfiguration() = runTest {
        coEvery { models.getDetectionModel() } returns OCRModel.Detection(OCRModelState.Installed("/detect"))
        coEvery { models.getRecognitionModelPath(OCRAlphabet.LATIN) } returns null

        assertFalse(detector.loadRequiredOcrModels(models, listOf(event(mockk<ScreenCondition.Number>()))))
        verify(exactly = 0) { detector.loadTextDetectionModels(any(), any()) }
    }

    private fun event(vararg screenConditions: ScreenCondition): ScreenEvent = mockk {
        every { conditions } returns screenConditions.toList()
    }
}
