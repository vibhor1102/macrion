/*
 * Copyright (C) 2025 Kevin Buzeau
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
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import io.github.vibhor1102.macrion.core.detection.data.TestResults
import io.github.vibhor1102.macrion.core.detection.data.TestImage
import io.github.vibhor1102.macrion.core.detection.data.getDetectionExactArea
import io.github.vibhor1102.macrion.core.detection.data.getBiggerThanScreenDetectionArea
import io.github.vibhor1102.macrion.core.detection.data.getInsideButTallerThanDetectionArea
import io.github.vibhor1102.macrion.core.detection.data.getInsideButWiderThanDetectionArea
import io.github.vibhor1102.macrion.core.detection.data.getValidCustomDetectionArea
import io.github.vibhor1102.macrion.core.detection.data.isValid
import io.github.vibhor1102.macrion.core.detection.utils.TEST_DETECTION_THRESHOLD_ALL
import io.github.vibhor1102.macrion.core.detection.utils.TEST_DETECTION_THRESHOLD_STANDARD
import io.github.vibhor1102.macrion.core.detection.utils.loadTestBitmap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith


@LargeTest
@RunWith(AndroidJUnit4::class)
class TemplateMatcherTests {

    private lateinit var context: Context
    private lateinit var testedDetector: ImageDetector

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        testedDetector = NativeDetector.newInstance() ?:
            throw IllegalStateException("Can't instantiate detector for tests")

        testedDetector.init()
    }

    @After
    fun tearDown() {
        testedDetector.close()
    }

    @Test
    fun legacyZeroToleranceCanMatchIdenticalFlatPixels() {
        val screen = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val condition = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val area = Rect(0, 0, screen.width, screen.height)
        testedDetector.setScreenBitmap(screen, "")
        try {
            assertTrue(testedDetector.detectImage(condition, 8, 8, area, 0).isDetected)
            condition.eraseColor(Color.BLUE)
            assertFalse(testedDetector.detectImage(condition, 8, 8, area, 0).isDetected)
        } finally {
            testedDetector.releaseScreenBitmap(screen)
            screen.recycle()
            condition.recycle()
        }
    }

    @Test
    fun flatColorMatchingRanksTheTrueColorAheadOfEquivalentGrayscalePixels() {
        val screen = Bitmap.createBitmap(100, 2, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(0, 129, 0))
            setPixel(99, 1, Color.RED)
        }
        val condition = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        testedDetector.setScreenBitmap(screen, "")
        try {
            val result = testedDetector.detectImage(condition, 1, 1, Rect(0, 0, 100, 2), 0)
            assertTrue(result.isDetected)
            assertEquals(Point(99, 1), result.position)
        } finally {
            testedDetector.releaseScreenBitmap(screen)
            screen.recycle()
            condition.recycle()
        }
    }

    @Test
    fun flatTemplateKeepsItsHsvToleranceEvenWhenPixelDistanceIsLarger() {
        val screen = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(150, 150, 150)) }
        val condition = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        testedDetector.setScreenBitmap(screen, "")
        try {
            assertTrue(testedDetector.detectImage(condition, 4, 4, Rect(0, 0, 8, 8), 20).isDetected)
        } finally {
            testedDetector.releaseScreenBitmap(screen)
            screen.recycle()
            condition.recycle()
        }
    }

    @Test
    fun patternSearchContinuesPastMoreThan64WrongColorCandidates() {
        val width = 203
        val screen = Bitmap.createBitmap(width, 4, Bitmap.Config.ARGB_8888)
        val condition = Bitmap.createBitmap(3, 4, Bitmap.Config.ARGB_8888)
        repeat(4) { y ->
            repeat(width) { x ->
                val color = when {
                    x % 2 == 1 -> Color.WHITE
                    x >= 200 -> Color.RED
                    else -> Color.rgb(0, 129, 0)
                }
                screen.setPixel(x, y, color)
            }
            condition.setPixel(0, y, Color.RED)
            condition.setPixel(1, y, Color.WHITE)
            condition.setPixel(2, y, Color.RED)
        }
        testedDetector.setScreenBitmap(screen, "")
        try {
            val result = testedDetector.detectImage(condition, 3, 4, Rect(0, 0, width, 4), 1)
            assertTrue(result.isDetected)
            assertEquals(201, result.position.x)
        } finally {
            testedDetector.releaseScreenBitmap(screen)
            screen.recycle()
            condition.recycle()
        }
    }

    @Test
    fun aWrongColorMatchDoesNotHideAnOverlappingValidMatch() {
        val screen = Bitmap.createBitmap(5, 4, Bitmap.Config.ARGB_8888)
        val condition = Bitmap.createBitmap(3, 4, Bitmap.Config.ARGB_8888)
        repeat(4) { y ->
            screen.setPixel(0, y, Color.rgb(0, 129, 0))
            screen.setPixel(1, y, Color.WHITE)
            screen.setPixel(2, y, Color.RED)
            screen.setPixel(3, y, Color.WHITE)
            screen.setPixel(4, y, Color.RED)
            condition.setPixel(0, y, Color.RED)
            condition.setPixel(1, y, Color.WHITE)
            condition.setPixel(2, y, Color.RED)
        }
        testedDetector.setScreenBitmap(screen, "")
        try {
            val result = testedDetector.detectImage(condition, 3, 4, Rect(0, 0, 5, 4), 1)
            assertTrue(result.isDetected)
            assertEquals(3, result.position.x)
        } finally {
            testedDetector.releaseScreenBitmap(screen)
            screen.recycle()
            condition.recycle()
        }
    }

    @Test
    fun resizingAConditionDoesNotOverwriteThePreviousBitmap() {
        val screen = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val first = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val second = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        val area = Rect(0, 0, screen.width, screen.height)

        testedDetector.setScreenBitmap(screen, "")
        try {
            testedDetector.detectImage(first, 16, 16, area, TEST_DETECTION_THRESHOLD_STANDARD)
            testedDetector.detectImage(second, 16, 16, area, TEST_DETECTION_THRESHOLD_STANDARD)
            assertEquals(Color.RED, first.getPixel(0, 0))
        } finally {
            testedDetector.releaseScreenBitmap(screen)
        }
    }

    @Test
    fun detection_Screen1_Condition1_WholeScreen() {
        // Given
        val screenImage = TestImage.Screen.TutorialWithTarget
        val conditionImage = TestImage.Condition.TutorialTargetBlue

        // When
        val result = testedDetector.executeImageDetectionTest(
            context = context,
            screenImage = screenImage,
            conditionImage = conditionImage,
            area = Rect(0, 0, screenImage.size.x, screenImage.size.y),
        )

        // Then
        assertTrue("Image detection failed", result?.isValid() == true)
    }

    @Test
    fun detection_Screen1_Condition1_InArea() {
        // Given
        val screenImage = TestImage.Screen.TutorialWithTarget
        val conditionImage = TestImage.Condition.TutorialTargetBlue
        val validArea = getValidCustomDetectionArea(screenImage, conditionImage)

        // When
        val result = testedDetector.executeImageDetectionTest(
            context = context,
            screenImage = screenImage,
            conditionImage = conditionImage,
            area = validArea,
        )

        // Then
        assertTrue("Image detection failed", result?.isValid() == true)
    }

    @Test
    fun detection_Screen1_Condition1_Exact() {
        // Given
        val screenImage = TestImage.Screen.TutorialWithTarget
        val conditionImage = TestImage.Condition.TutorialTargetBlue
        val exactArea = getDetectionExactArea(screenImage, conditionImage)

        // When
        val result = testedDetector.executeImageDetectionTest(
            context = context,
            screenImage = screenImage,
            conditionImage = conditionImage,
            area = exactArea,
        )

        // Then
        assertTrue("Image detection failed", result?.isValid() == true)
    }

    @Test
    fun detection_Detection_Area_Bigger_Than_Screen() {
        // Given
        val screenImage = TestImage.Screen.TutorialWithTarget
        val conditionImage = TestImage.Condition.TutorialTargetBlue
        val outOfScreenArea = getBiggerThanScreenDetectionArea(screenImage)

        // When
        val result = testedDetector.executeImageDetectionTest(
            context = context,
            screenImage = screenImage,
            conditionImage = conditionImage,
            area = outOfScreenArea,
        )

        // Then
        assertTrue("Image detection failed", result?.isValid() == false)
    }

    @Test
    fun detection_Detection_Area_Inside_But_Wider_Than_Screen() {
        // Given
        val screenImage = TestImage.Screen.TutorialWithTarget
        val conditionImage = TestImage.Condition.TutorialTargetBlue
        val outOfScreenArea = getInsideButWiderThanDetectionArea(screenImage)

        // When
        val result = testedDetector.executeImageDetectionTest(
            context = context,
            screenImage = screenImage,
            conditionImage = conditionImage,
            area = outOfScreenArea,
        )

        // Then
        assertTrue("Image detection failed", result?.isValid() == false)
    }

    @Test
    fun detection_Detection_Area_Inside_But_Taller_Than_Screen() {
        // Given
        val screenImage = TestImage.Screen.TutorialWithTarget
        val conditionImage = TestImage.Condition.TutorialTargetBlue
        val outOfScreenArea = getInsideButTallerThanDetectionArea(screenImage)

        // When
        val result = testedDetector.executeImageDetectionTest(
            context = context,
            screenImage = screenImage,
            conditionImage = conditionImage,
            area = outOfScreenArea,
        )

        // Then
        assertTrue("Image detection failed", result?.isValid() == false)
    }

    @Test
    fun detection_ColorCondition_ColorScreen_IsDetected() {
        // Given
        val screenImage = TestImage.Screen.TutorialWithTarget
        val conditionImage = TestImage.Condition.TutorialTargetBlue
        val screenBitmap = context.loadTestBitmap(screenImage)
        val conditionBitmap = context.loadTestBitmap(conditionImage)

        // When
        testedDetector.setScreenBitmap(screenBitmap, "")
        val result = testedDetector.detectImage(
            conditionBitmap = conditionBitmap,
            conditionWidth = conditionBitmap.width,
            conditionHeight = conditionBitmap.height,
            detectionArea = Rect(0, 0, screenImage.size.x, screenImage.size.y),
            threshold = TEST_DETECTION_THRESHOLD_STANDARD,
        )

        // Then
        assertTrue("Color condition should match color screen", result.isDetected)
    }

    @Test
    fun detection_GrayscaleCondition_ColorScreen_IsNotDetected() {
        // Given
        val screenImage = TestImage.Screen.TutorialWithTarget
        val conditionImage = TestImage.Condition.TutorialTargetGrayscale
        val screenBitmap = context.loadTestBitmap(screenImage)
        val conditionBitmap = context.loadTestBitmap(conditionImage)

        // When
        testedDetector.setScreenBitmap(screenBitmap, "")
        val result = testedDetector.detectImage(
            conditionBitmap = conditionBitmap,
            conditionWidth = conditionBitmap.width,
            conditionHeight = conditionBitmap.height,
            detectionArea = Rect(0, 0, screenImage.size.x, screenImage.size.y),
            threshold = TEST_DETECTION_THRESHOLD_STANDARD,
        )

        // Then
        assertFalse("Grayscale condition should not match color screen", result.isDetected)
    }

    private fun ImageDetector.executeImageDetectionTest(
        context: Context,
        screenImage: TestImage.Screen,
        conditionImage: TestImage.Condition,
        area: Rect,
    ): TestResults? = conditionImage.expectedResults[screenImage]?.let { expectedResults ->
         val screenBitmap = context.loadTestBitmap(screenImage)
            val conditionBitmap = context.loadTestBitmap(conditionImage)

            setScreenBitmap(screenBitmap, "")

            val results = detectImage(
                conditionBitmap = conditionBitmap,
                conditionWidth = conditionBitmap.width,
                conditionHeight = conditionBitmap.height,
                detectionArea = area,
                threshold = TEST_DETECTION_THRESHOLD_ALL,
            )

            TestResults(
                expectedCenterPosition = expectedResults.centerPosition,
                actualCenterPosition = Point(results.position),
                expectedConfidence = expectedResults.quality,
                actualConfidence = results.confidenceRate,
            )
        }
}


