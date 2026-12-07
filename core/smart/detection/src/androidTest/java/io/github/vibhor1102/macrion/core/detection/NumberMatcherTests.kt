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
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import io.github.vibhor1102.macrion.core.detection.data.NumberTestCase
import io.github.vibhor1102.macrion.core.detection.data.TestImage
import io.github.vibhor1102.macrion.core.detection.utils.TEST_OCR_LATIN_ID
import io.github.vibhor1102.macrion.core.detection.utils.extractTestOcrModels
import io.github.vibhor1102.macrion.core.detection.utils.loadTestBitmap
import io.github.vibhor1102.macrion.core.detection.utils.renderNumberScreen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        if (::screenBitmap.isInitialized) {
            testedDetector.releaseScreenBitmap(screenBitmap)
            screenBitmap.recycle()
        }
        if (::testedDetector.isInitialized) testedDetector.close()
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
    fun numberRecognitionPrefersLatinAndSurvivesFailedReplacement() {
        val (detectionPath, models) = context.extractTestOcrModels()
        val example = TestImage.NumberConditionsScreen.numberTestCases.first()
        val mixedModels = models + ("ARABIC" to models.getValue(TEST_OCR_LATIN_ID))
        assertTrue(testedDetector.loadTextDetectionModels(detectionPath, mixedModels))
        assertNumberDetected(example)

        assertFalse(testedDetector.loadTextDetectionModels(detectionPath, mixedModels + ("MISSING" to "$detectionPath/missing")))
        assertFalse(testedDetector.loadTextDetectionModels(detectionPath, emptyMap()))
        assertNumberDetected(example)
    }

    @Test
    fun autoPreservesSavedSingleSeparatorInterpretations() {
        val cases = TestImage.NumberConditionsScreen.numberTestCases
        assertNumberDetected(cases[3].copy(expectedValue = 42.588, numberFormatType = NumberFormatType.AUTO))
        assertNumberDetected(cases[4].copy(expectedValue = 42588.0, numberFormatType = NumberFormatType.AUTO))
    }

    @Test
    fun autoPreservesLegacyCommaGrouping() {
        for ((label, expected) in listOf("-,123" to -123.0, "1234,567" to 1234567.0)) {
            withRecognizedNumberFixture(label) { area ->
                assertNumberDetected(NumberTestCase(area, expected, NumberFormatType.AUTO))
            }
        }
    }

    @Test
    fun autoUsesExplicitSpaceGroupingAndRecognizesRepeatedDots() {
        for ((label, expected) in listOf("1 234,567" to 1234.567, "1.234.567" to 1234567.0)) {
            withRecognizedNumberFixture(label) { area ->
                assertNumberDetected(NumberTestCase(area, expected, NumberFormatType.AUTO))
            }
        }
    }

    @Test
    fun malformedNumberCannotMatchByParsingJustItsPrefix() = withRecognizedNumberFixture("12.3.4") { area ->
        assertFalse(testedDetector.detectNumber(area, 0).isDetected)
    }

    private fun withRecognizedNumberFixture(label: String, check: (Rect) -> Unit) {
        val bitmap = renderNumberScreen(listOf(label))
        val area = Rect(0, 0, bitmap.width, bitmap.height)
        testedDetector.setScreenBitmap(bitmap, "")
        try {
            assertTrue("Fixture must be recognized as drawn",
                testedDetector.detectText(label, TEST_OCR_LATIN_ID, area, 100).isDetected)
            check(area)
        } finally {
            testedDetector.releaseScreenBitmap(bitmap)
            bitmap.recycle()
        }
    }

    @Test
    fun unknownRecognitionModelIsAnError() {
        val example = TestImage.NumberConditionsScreen.numberTestCases.first()
        val error = runCatching {
            testedDetector.detectText("42", "MISSING", example.detectionArea, 90)
        }.exceptionOrNull()
        assertTrue(error is RuntimeException && error.message.orEmpty().contains("recognition model is not loaded"))
        assertNumberDetected(example)
    }

    @Test
    fun missingRecognitionOutputIsReportedForTextAndNumber() {
        val (detectionPath, models) = context.extractTestOcrModels()
        val original = File(models.getValue(TEST_OCR_LATIN_ID))
        val modified = File.createTempFile("ocr-fixture-", null, context.cacheDir)
        check(modified.delete() && modified.mkdir())
        try {
            for (filename in listOf("rec.ncnn.param", "rec.ncnn.bin", "dict.txt")) {
                original.resolve(filename).copyTo(modified.resolve(filename))
            }
            val parameters = modified.resolve("rec.ncnn.param")
            val outputName = Regex("\\bout0\\b")
            val contents = parameters.readText()
            assertTrue(outputName.containsMatchIn(contents))
            parameters.writeText(contents.replace(outputName, "test_missing_output"))
            assertTrue(testedDetector.loadTextDetectionModels(detectionPath, mapOf(TEST_OCR_LATIN_ID to modified.path)))
            val area = TestImage.NumberConditionsScreen.numberTestCases.first().detectionArea
            val textError = runCatching { testedDetector.detectText("42", TEST_OCR_LATIN_ID, area, 90) }.exceptionOrNull()
            val numberError = runCatching { testedDetector.detectNumber(area, 0) }.exceptionOrNull()
            assertTrue(textError?.message.orEmpty().contains("OCR recognition inference failed"))
            assertTrue(numberError?.message.orEmpty().contains("OCR recognition inference failed"))
        } finally {
            modified.deleteRecursively()
        }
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
