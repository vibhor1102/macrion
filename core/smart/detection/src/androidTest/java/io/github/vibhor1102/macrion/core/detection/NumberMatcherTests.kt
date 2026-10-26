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
package io.github.vibhor1102.macrion.core.detection

import android.content.Context
import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import io.github.vibhor1102.macrion.core.detection.data.NumberTestCase
import io.github.vibhor1102.macrion.core.detection.data.TestImage
import io.github.vibhor1102.macrion.core.detection.utils.extractTestOcrModels
import io.github.vibhor1102.macrion.core.detection.utils.loadTestBitmap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@LargeTest
@RunWith(AndroidJUnit4::class)
class NumberMatcherTests {

    private lateinit var context: Context
    private lateinit var testedDetector: ImageDetector
    private lateinit var screenBitmap: Bitmap

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        testedDetector = NativeDetector.newInstance()
            ?: throw IllegalStateException("Can't instantiate detector for tests")

        testedDetector.init()

        val (detectModelPath, recognitionModels) = context.extractTestOcrModels()
        val modelsLoaded = testedDetector.loadTextDetectionModels(detectModelPath, recognitionModels)
        assertTrue("OCR models failed to load", modelsLoaded)

        screenBitmap = context.loadTestBitmap(TestImage.NumberConditionsScreen)
        testedDetector.setScreenBitmap(screenBitmap, "")
    }

    @After
    fun tearDown() {
        testedDetector.close()
    }

    @Test
    fun detection_Number_42_Auto() {
        assertNumberDetected(TestImage.NumberConditionsScreen.numberTestCases[0])
    }

    @Test
    fun detection_Number_42dot5_DotDecimal() {
        assertNumberDetected(TestImage.NumberConditionsScreen.numberTestCases[1])
    }

    @Test
    fun detection_Number_42comma5_CommaDecimal() {
        assertNumberDetected(TestImage.NumberConditionsScreen.numberTestCases[2])
    }

    @Test
    fun detection_Number_42dot588_DotDecimal() {
        assertNumberDetected(TestImage.NumberConditionsScreen.numberTestCases[3])
    }

    @Test
    fun detection_Number_42comma588_CommaDecimal() {
        assertNumberDetected(TestImage.NumberConditionsScreen.numberTestCases[4])
    }

    @Test
    fun detection_Number_1dot234dot567comma890_CommaDecimal() {
        assertNumberDetected(TestImage.NumberConditionsScreen.numberTestCases[5])
    }

    @Test
    fun detection_Number_1comma234comma567dot890_DotDecimal() {
        assertNumberDetected(TestImage.NumberConditionsScreen.numberTestCases[6])
    }

    @Test
    fun detection_AutoRejectsAmbiguousDotAndCommaWhileExplicitFormatsStillWork() {
        for (index in listOf(3, 4)) {
            val testCase = TestImage.NumberConditionsScreen.numberTestCases[index]
            // Establish that this same crop really was recognized before
            // checking absence; an OCR failure must not make this test pass.
            assertNumberDetected(testCase)
            val automatic = testedDetector.detectNumber(testCase.detectionArea, 0, NumberFormatType.AUTO)
            assertFalse("Auto must not guess the separators for ${testCase.expectedValue}", automatic.isDetected)
            assertNull("An unsuccessful parse must not publish a sentinel number", automatic.numberDetected)
        }
    }

    @Test
    fun detection_UnknownRecognizerIsAnErrorAndTheLoadedRecognizerRemainsUsable() {
        val area = TestImage.NumberConditionsScreen.numberTestCases[0].detectionArea
        assertNumberDetected(TestImage.NumberConditionsScreen.numberTestCases[0])
        val rawError = runCatching { testedDetector.readText("NOT_LOADED", area) }.exceptionOrNull()
        assertTrue("Raw OCR silently accepted an unloaded recognizer: $rawError",
            rawError?.message.orEmpty().contains("recognition model is not loaded"))
        val checkError = runCatching { testedDetector.detectText("42", "NOT_LOADED", area, 80) }.exceptionOrNull()
        assertTrue("A saved text check silently accepted an unloaded recognizer: $checkError",
            checkError?.message.orEmpty().contains("recognition model is not loaded"))
        assertTrue("The valid recognizer stopped working after a refused request", testedDetector.readText("LATIN", area).isNotEmpty())
        assertNumberDetected(TestImage.NumberConditionsScreen.numberTestCases[0])
    }

    @Test
    fun detection_RecognitionFailureIsNotAnAbsentNumberOrRawTextObservation() {
        withRecognitionOverride({ directory ->
            // A valid graph/model with an unavailable requested output makes
            // inference fail after model initialization succeeds.
            val parameters = File(directory, "rec.ncnn.param")
            val original = parameters.readText()
            assertTrue("The test model no longer exposes out0", Regex("\\bout0\\b").containsMatchIn(original))
            parameters.writeText(original.replace(Regex("\\bout0\\b"), "test_missing_output"))
        }) {
            assertOcrFailure("inference failed")
        }
    }

    @Test
    fun detection_IncompatibleDictionaryIsAnErrorInsteadOfAPartialRecognition() {
        withRecognitionOverride({ directory -> File(directory, "dict.txt").writeText("A\n") }) {
            assertOcrFailure("does not match its character dictionary")
        }
    }

    @Test
    fun detection_FailedModelReplacementPreservesLoadedTextAndNumericRecognition() {
        val example = TestImage.NumberConditionsScreen.numberTestCases[0]
        assertNumberDetected(example)
        val (detection, recognition) = context.extractTestOcrModels()
        val missing = File(context.cacheDir, "missing-ocr-model-${System.nanoTime()}").absolutePath
        assertFalse(File(missing).exists())
        for ((candidateDetection, candidateRecognition) in listOf(
            missing to recognition,
            detection to (recognition + ("ARABIC" to missing)),
            detection to mapOf("ARABIC" to missing),
            detection to (recognition + ("ZZ_MISSING" to missing)),
            detection to emptyMap(),
        )) {
            assertFalse("The invalid candidate pipeline unexpectedly loaded",
                testedDetector.loadTextDetectionModels(candidateDetection, candidateRecognition))
            assertTrue("A failed replacement discarded the working Latin recognizer",
                testedDetector.readText("LATIN", example.detectionArea).isNotEmpty())
            assertTrue("A failed replacement broke saved text checks",
                testedDetector.detectText("42", "LATIN", example.detectionArea, 80).isDetected)
            assertNumberDetected(example)
        }
        assertTrue(testedDetector.loadTextDetectionModels(detection, recognition))
        assertNumberDetected(example)
    }

    private fun assertOcrFailure(message: String) {
        val area = TestImage.NumberConditionsScreen.numberTestCases[0].detectionArea
        val raw = runCatching { testedDetector.readText("LATIN", area) }.exceptionOrNull()
        assertTrue("Raw OCR hid the expected $message failure: $raw", raw?.message.orEmpty().contains(message))
        val numeric = runCatching { testedDetector.detectNumber(area, 0) }.exceptionOrNull()
        assertTrue("Number detection hid the expected $message failure: $numeric", numeric?.message.orEmpty().contains(message))
        val text = runCatching { testedDetector.detectText("42", "LATIN", area, 80) }.exceptionOrNull()
        assertTrue("Text detection hid the expected $message failure: $text", text?.message.orEmpty().contains(message))
    }

    private fun withRecognitionOverride(modify: (File) -> Unit, block: () -> Unit) {
        val example = TestImage.NumberConditionsScreen.numberTestCases[0]
        assertNumberDetected(example) // Establish OCR works before deliberately breaking its copied model.
        val (detection, recognition) = context.extractTestOcrModels()
        val copy = File(context.cacheDir, "test-ocr-failure-${System.nanoTime()}")
        try {
            assertTrue(copy.mkdirs())
            for (filename in listOf("rec.ncnn.param", "rec.ncnn.bin", "dict.txt")) {
                File(recognition.getValue("LATIN"), filename).copyTo(File(copy, filename))
            }
            modify(copy)
            assertTrue("The deliberate failure fixture must load before inference",
                testedDetector.loadTextDetectionModels(detection, mapOf("LATIN" to copy.absolutePath)))
            block()
        } finally {
            try {
                assertTrue("The original OCR models could not be restored", testedDetector.loadTextDetectionModels(detection, recognition))
            } finally {
                copy.deleteRecursively()
            }
        }
        assertNumberDetected(example)
    }

    private fun assertNumberDetected(testCase: NumberTestCase) {
        val result = testedDetector.detectNumber(
            detectionArea = testCase.detectionArea,
            threshold = 0,
            numberFormatType = testCase.numberFormatType,
        )

        assertTrue("Number not detected in area ${testCase.detectionArea}", result.isDetected)
        assertNotNull("numberDetected is null for area ${testCase.detectionArea}", result.numberDetected)
        assertEquals(
            "Wrong value detected for area ${testCase.detectionArea}",
            testCase.expectedValue,
            result.numberDetected!!,
            DETECTION_NUMBER_DELTA,
        )
    }

    private companion object {
        const val DETECTION_NUMBER_DELTA = 0.001
    }
}
