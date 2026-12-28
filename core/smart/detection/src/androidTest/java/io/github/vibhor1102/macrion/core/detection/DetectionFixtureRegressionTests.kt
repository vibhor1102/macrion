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
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import io.github.vibhor1102.macrion.core.detection.utils.extractTestOcrModels
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * Unified PNG fixture-driven instrumentation suite verifying reliability (positive/negative accuracy)
 * and execution latency across all four Macrion condition detectors: Image, Color, Text, and Number.
 */
@LargeTest
@RunWith(AndroidJUnit4::class)
class DetectionFixtureRegressionTests {

    private lateinit var context: Context
    private lateinit var detector: ImageDetector
    private lateinit var latinModelId: String

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        detector = NativeDetector.newInstance()
            ?: error("Failed to load native smartautoclicker library")
        detector.init()
        val (detectModelPath, recognitionModels) = context.extractTestOcrModels()
        latinModelId = recognitionModels.keys.first()
        assertTrue(
            "Failed to load test OCR models",
            detector.loadTextDetectionModels(detectModelPath, recognitionModels),
        )
    }

    @After
    fun tearDown() {
        detector.close()
    }

    @Test
    fun imageMatchingOnPngFixturesSupportsPositiveAndNegativeRegions() {
        withFixtureBitmap("04_outlines_shadows_effects.png") { screen04 ->
            val playNowCrop = cropBitmap(screen04, PLAY_NOW_BUTTON_RECT)
            try {
                val positive = detector.detectImage(
                    conditionBitmap = playNowCrop,
                    conditionWidth = PLAY_NOW_BUTTON_RECT.width(),
                    conditionHeight = PLAY_NOW_BUTTON_RECT.height(),
                    detectionArea = Rect(0, 940, 1080, 1100),
                    threshold = 10,
                )
                assertTrue("Expected PLAY NOW button crop to match", positive.isDetected)
                assertTrue("Expected confidence >= 0.98, got ${positive.confidenceRate}", positive.confidenceRate >= 0.98)
                assertNearPoint(Point(278, 1014), positive.position, delta = 5)

                val wrongRegion = detector.detectImage(
                    conditionBitmap = playNowCrop,
                    conditionWidth = PLAY_NOW_BUTTON_RECT.width(),
                    conditionHeight = PLAY_NOW_BUTTON_RECT.height(),
                    detectionArea = CLAIM_250_BUTTON_RECT,
                    threshold = 10,
                )
                assertFalse("Expected PLAY NOW crop not to match CLAIM +250 area", wrongRegion.isDetected)
            } finally {
                playNowCrop.recycle()
            }
        }

        withFixtureBitmap("02_numbers_formats_hud.png") { screen02 ->
            val scoreCardRect = Rect(56, 853, 510, 983)
            val coinsCardRect = Rect(56, 1018, 510, 1148)
            val scoreCardCrop = cropBitmap(screen02, scoreCardRect)
            try {
                val fullMatch = detector.detectImage(
                    conditionBitmap = scoreCardCrop,
                    conditionWidth = scoreCardRect.width(),
                    conditionHeight = scoreCardRect.height(),
                    detectionArea = Rect(0, 0, screen02.width, screen02.height),
                    threshold = 10,
                )
                assertTrue("Expected SCORE HUD card to match anywhere on fixture 02", fullMatch.isDetected)
                assertTrue("Expected confidence >= 0.98, got ${fullMatch.confidenceRate}", fullMatch.confidenceRate >= 0.98)
                assertNearPoint(Point(283, 918), fullMatch.position, delta = 5)

                val mismatch = detector.detectImage(
                    conditionBitmap = scoreCardCrop,
                    conditionWidth = scoreCardRect.width(),
                    conditionHeight = scoreCardRect.height(),
                    detectionArea = coinsCardRect,
                    threshold = 10,
                )
                assertFalse("Expected SCORE card not to match COINS card area", mismatch.isDetected)
            } finally {
                scoreCardCrop.recycle()
            }
        }
    }

    @Test
    fun colorMatchingOnPngFixturesVerifiesExactSwatchesAndRejectsMismatches() {
        withFixtureBitmap("03_contrast_colors_backgrounds.png") { _ ->
            val navy = Color.rgb(18, 28, 62)
            val purple = Color.rgb(60, 20, 80)
            val maroon = Color.rgb(115, 28, 32)
            val cream = Color.rgb(235, 222, 195)

            assertTrue(detector.detectColor(navy, Rect(850, 430, 950, 485), 5).isDetected)
            assertTrue(detector.detectColor(purple, Rect(850, 535, 950, 590), 5).isDetected)
            assertTrue(detector.detectColor(maroon, Rect(850, 845, 950, 900), 5).isDetected)
            assertTrue(detector.detectColor(cream, Rect(850, 950, 950, 1005), 5).isDetected)

            assertFalse(detector.detectColor(navy, Rect(850, 535, 950, 590), 5).isDetected)
            assertFalse(detector.detectColor(cream, Rect(850, 220, 950, 280), 5).isDetected)
        }

        withFixtureBitmap("04_outlines_shadows_effects.png") { _ ->
            val playGreen = Color.rgb(46, 175, 80)
            assertTrue(detector.detectColor(playGreen, Rect(430, 980, 480, 1040), 5).isDetected)
            assertFalse(detector.detectColor(playGreen, CLAIM_250_BUTTON_RECT, 5).isDetected)
        }
    }

    @Test
    fun textMatchingCoversFontSizesLeadingGlyphsContrastOutlinesAndRowSeparation() {
        withFixtureBitmap("01_sizes_weights_fonts.png") { _ ->
            assertTextMatch(Rect(36, 230, 320, 270), "Play Round 18px START", 75)
            assertTextMatch(Rect(36, 265, 370, 315), "Play Round 24px START", 80)
            assertTextMatch(Rect(36, 365, 600, 440), "Play Round 44px START", 85)
            assertTextMatch(Rect(36, 530, 1020, 650), "Play Round 84px START", 85)
            assertTextMatch(Rect(36, 700, 520, 754), "Thin Condensed: Collect 250 Coins", 80)

            // Reproduces the reported single-line tight ROI around Serif Regular.
            val singleLineSerifRoi = Rect(27, 869, 918, 939)
            assertTextMatch(singleLineSerifRoi, "Serif Regular: Chapter IV - Victory", 90)

            // Reproduces the reported tight ROI containing Serif Regular above Serif Bold.
            val tightSerifRoi = Rect(36, 875, 920, 1000)
            assertTextMatch(tightSerifRoi, "Serif Bold: Defeat the Boss", 90)
            val serifRegularResult = assertTextMatch(tightSerifRoi, "Serif Regular: Chapter IV - Victory", 90)
            assertTrue(
                "Expected clean trimmed Serif Regular candidate in: ${serifRegularResult.ocrCandidates}",
                serifRegularResult.ocrCandidates.any {
                    it.text.startsWith("Serif Regular", ignoreCase = true) &&
                        it.text.contains("Chapter IV", ignoreCase = true)
                },
            )

            val absent = detector.detectText("Missing Button Label", latinModelId, tightSerifRoi, 60)
            assertFalse("Unrelated text should not match", absent.isDetected)

            // Reproduces the 6-line full-panel ROI that previously merged Serif Regular + Serif Bold into "ssater".
            val sixLinePanelRoi = Rect(28, 865, 890, 1245)
            val sixLineSerifResult = assertTextMatch(sixLinePanelRoi, "Serif Regular: Chapter IV - Victory", 90)
            assertTrue(
                "Expected >= 6 separated line candidates in $sixLinePanelRoi, got: ${sixLineSerifResult.ocrCandidates}",
                sixLineSerifResult.ocrCandidates.size >= 6,
            )
            assertTextMatch(sixLinePanelRoi, "Serif Bold: Defeat the Boss", 90)
            assertTextMatch(sixLinePanelRoi, "Monospace: HP 1024 / MP 085", 85)
            assertTextMatch(sixLinePanelRoi, "Bold Italic: Bonus Stage x3", 90)
            assertTextMatch(sixLinePanelRoi, "Code Bold Italic: score_v2 = 98.5", 90)
            assertTextMatch(sixLinePanelRoi, "Script Style: Continue? Yes /No", 80)
        }

        withFixtureBitmap("03_contrast_colors_backgrounds.png") { _ ->
            assertTextMatch(Rect(56, 311, 1024, 397), "High: White on Black START", 75)
            assertTextMatch(Rect(56, 415, 1024, 501), "Neon: Cyan on Navy BONUS +50", 75)
            assertTextMatch(Rect(56, 519, 1024, 605), "Arcade: Yellow on Purple 99.5%", 75)
        }

        withFixtureBitmap("04_outlines_shadows_effects.png") { _ ->
            assertTextMatch(PLAY_NOW_BUTTON_RECT, "PLAY NOW", 80)
            assertTextMatch(CLAIM_250_BUTTON_RECT, "CLAIM +250", 80)
            assertTextMatch(Rect(40, 605, 800, 705), "Hard Shadow: PLAY NOW", 75)
            assertTextMatch(Rect(40, 285, 850, 375), "Thick Outline (5px): VICTORY!", 75)
            assertTextMatch(Rect(40, 375, 850, 465), "Heavy Outline (8px): LEVEL 99", 75)
            assertTextMatch(Rect(96, 1130, 984, 1248), "ROUND OVER 00:15", 80)
        }

        withFixtureBitmap("05_spacing_rotation_layout.png") { _ ->
            val stackedRowsRoi = Rect(40, 495, 760, 645)
            val row1 = assertTextMatch(stackedRowsRoi, "Row 1: Attack Power +450", 75)
            assertTrue("Expected at least 3 separate row candidates, got ${row1.ocrCandidates.size}", row1.ocrCandidates.size >= 3)
            assertTextMatch(stackedRowsRoi, "Row 2: Defense Shield +320", 75)
            assertTextMatch(stackedRowsRoi, "Row 3: Critical Chance 18.5%", 75)

            val row1Only = detector.detectText(
                conditionText = "Row 2: Defense Shield +320",
                recognitionModelId = latinModelId,
                detectionArea = Rect(40, 495, 760, 545),
                threshold = 80,
            )
            assertFalse("Row 2 text should not match inside Row 1 ROI", row1Only.isDetected)
        }
    }

    @Test
    fun numberMatchingOnPngFixturesParsesFormatsAndRejectsNonNumericRegions() {
        withFixtureBitmap("02_numbers_formats_hud.png") { _ ->
            val scoreResult = detector.detectNumber(
                detectionArea = Rect(70, 895, 360, 975),
                threshold = 80,
                numberFormatType = NumberFormatType.AUTO,
            )
            assertTrue("Expected SCORE number to be detected", scoreResult.isDetected)
            assertNotNull(scoreResult.numberDetected)
            assertEquals(12480.0, scoreResult.numberDetected!!, 0.001)

            val dotDecimalResult = detector.detectNumber(
                detectionArea = Rect(422, 336, 680, 396),
                threshold = 80,
                numberFormatType = NumberFormatType.DOT_DECIMAL,
            )
            assertTrue("Expected dot-decimal number 1,234,567.89 to be detected", dotDecimalResult.isDetected)
            assertNotNull(dotDecimalResult.numberDetected)
            assertEquals(1234567.89, dotDecimalResult.numberDetected!!, 0.01)

            val signedNegativeResult = detector.detectNumber(
                detectionArea = Rect(336, 532, 580, 594),
                threshold = 80,
                numberFormatType = NumberFormatType.DOT_DECIMAL,
            )
            assertTrue("Expected signed -1,250.75 to be detected", signedNegativeResult.isDetected)
            assertNotNull(signedNegativeResult.numberDetected)
            assertEquals(-1250.75, signedNegativeResult.numberDetected!!, 0.001)

            val coinsResult = detector.detectNumber(
                detectionArea = Rect(70, 1058, 450, 1142),
                threshold = 80,
                numberFormatType = NumberFormatType.COMMA_DECIMAL,
            )
            assertTrue("Expected COINS European-format number to be detected", coinsResult.isDetected)
            assertNotNull(coinsResult.numberDetected)
            assertEquals(987654.32, coinsResult.numberDetected!!, 0.01)

            val prefixedMultiplierResult = detector.detectNumber(
                detectionArea = Rect(554, 895, 820, 975),
                threshold = 80,
                numberFormatType = NumberFormatType.AUTO,
            )
            assertFalse("Prefixed 'x4.25' should be rejected by pure-number parser", prefixedMultiplierResult.isDetected)
            assertNull(prefixedMultiplierResult.numberDetected)

            val labelOnlyResult = detector.detectNumber(
                detectionArea = Rect(70, 860, 210, 896),
                threshold = 80,
                numberFormatType = NumberFormatType.AUTO,
            )
            assertFalse("Text-only SCORE label should not match as a number", labelOnlyResult.isDetected)
            assertNull(labelOnlyResult.numberDetected)
        }

        withFixtureBitmap("01_sizes_weights_fonts.png") { _ ->
            val nonNumericTextResult = detector.detectNumber(
                detectionArea = Rect(36, 818, 535, 868),
                threshold = 80,
                numberFormatType = NumberFormatType.AUTO,
            )
            assertFalse("Text without digits should not match as a number", nonNumericTextResult.isDetected)
            assertNull(nonNumericTextResult.numberDetected)
        }
    }

    @Test
    fun latencyAcrossAllFourConditionTypesStaysWithinBudget() {
        org.junit.Assume.assumeTrue(
            "Opt-in latency budget benchmark (-e runBenchmarks true)",
            androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("runBenchmarks") == "true",
        )
        var colorMs = 0L
        var imageMs = 0L
        var textMs = 0L
        var numberMs = 0L

        withFixtureBitmap("04_outlines_shadows_effects.png") { screen04 ->
            val playNowCrop = cropBitmap(screen04, PLAY_NOW_BUTTON_RECT)
            try {
                // Warm up NCNN / OpenCV code paths before measuring steady-state latency.
                detector.detectColor(Color.rgb(46, 175, 80), Rect(430, 980, 480, 1040), 5)
                detector.detectImage(playNowCrop, PLAY_NOW_BUTTON_RECT.width(), PLAY_NOW_BUTTON_RECT.height(), Rect(0, 940, 1080, 1100), 10)
                detector.detectText("PLAY NOW", latinModelId, PLAY_NOW_BUTTON_RECT, 85)

                colorMs = measureMs {
                    assertTrue(detector.detectColor(Color.rgb(46, 175, 80), Rect(430, 980, 480, 1040), 5).isDetected)
                }
                imageMs = measureMs {
                    assertTrue(
                        detector.detectImage(
                            conditionBitmap = playNowCrop,
                            conditionWidth = PLAY_NOW_BUTTON_RECT.width(),
                            conditionHeight = PLAY_NOW_BUTTON_RECT.height(),
                            detectionArea = Rect(0, 940, 1080, 1100),
                            threshold = 10,
                        ).isDetected,
                    )
                }
                textMs = measureMs {
                    assertTrue(detector.detectText("PLAY NOW", latinModelId, PLAY_NOW_BUTTON_RECT, 85).isDetected)
                }
            } finally {
                playNowCrop.recycle()
            }
        }

        withFixtureBitmap("02_numbers_formats_hud.png") { _ ->
            numberMs = measureMs {
                val res = detector.detectNumber(Rect(70, 895, 360, 975), 80, NumberFormatType.AUTO)
                assertTrue(res.isDetected)
            }
        }

        Log.i(
            TAG,
            "Condition latencies (ms): color=$colorMs, image=$imageMs, text=$textMs, number=$numberMs",
        )
        assertTrue("Color latency ${colorMs}ms exceeded 250ms budget", colorMs <= 250L)
        assertTrue("Image latency ${imageMs}ms exceeded 1500ms budget", imageMs <= 1500L)
        assertTrue("Text latency ${textMs}ms exceeded 5000ms budget", textMs <= 5000L)
        assertTrue("Number latency ${numberMs}ms exceeded 5000ms budget", numberMs <= 5000L)
    }

    @Test
    fun textAndConditionMatchingCoverMediumContrastParagraphsAndVaryingLineHeights() {
        withFixtureBitmap("06_paragraphs_medium_contrast.png") { screen06 ->
            // Panel 1: Tightly spaced 5-line serif/sans RPG paragraph on textured slate-teal card.
            val panel1ParagraphRoi = Rect(48, 200, 700, 455)
            val p1First = assertTextMatch(panel1ParagraphRoi, "Serif Quest: Chapter IV Begins", 85)
            assertTrue(
                "Expected >= 5 separated lines in Panel 1, got: ${p1First.ocrCandidates}",
                p1First.ocrCandidates.size >= 5,
            )
            assertTextMatch(panel1ParagraphRoi, "Defeat the Shadow Warden at Dusk", 85)
            assertTextMatch(panel1ParagraphRoi, "Collect 125 Silver Shards in Ruins", 85)
            assertTextMatch(panel1ParagraphRoi, "Save your Progress before Boss", 85)
            assertTextMatch(panel1ParagraphRoi, "Reward: 500 Gold + Mystic Key", 85)

            // Panel 2: Mixed line heights (56px title -> 28px subline -> 24px body -> 40px XP -> 22px footer) in one ROI.
            val panel2MixedRoi = Rect(48, 610, 620, 940)
            val p2Header = assertTextMatch(panel2MixedRoi, "SEASON IV: TRIALS", 85)
            assertTrue(
                "Expected >= 6 separated lines in mixed-height Panel 2, got: ${p2Header.ocrCandidates}",
                p2Header.ocrCandidates.size >= 6,
            )
            assertTextMatch(panel2MixedRoi, "Subtitle: Arena Qualifier Round 2", 85)
            assertTextMatch(panel2MixedRoi, "Entry requires Stage 3 Clear and", 85)
            assertTextMatch(panel2MixedRoi, "Active Guild Buffs stay Enabled.", 85)
            assertTextMatch(panel2MixedRoi, "WIN BONUS: +750 XP", 85)
            assertTextMatch(panel2MixedRoi, "Note: Bonus resets daily at 04:00 UTC", 80)

            // Panel 3: Dark slate ink on muted sage-grey card.
            val panel3SageRoi = Rect(48, 1155, 650, 1400)
            val p3First = assertTextMatch(panel3SageRoi, "SYSTEM ALERT: Low Energy Warning", 85)
            assertTrue(
                "Expected >= 5 separated lines in Panel 3, got: ${p3First.ocrCandidates}",
                p3First.ocrCandidates.size >= 5,
            )
            assertTextMatch(panel3SageRoi, "Shield Generator Output at 42%", 85)
            assertTextMatch(panel3SageRoi, "Transfer Reserve Cells to Core?", 85)
            assertTextMatch(panel3SageRoi, "Confirm Action within 15 Seconds", 85)
            assertTextMatch(panel3SageRoi, "Press Cancel to Abort Sequence", 85)

            // Panel 4: Medium-contrast numbers, buttons, and color swatches.
            val hpResult = detector.detectNumber(Rect(105, 1645, 225, 1695), 80, NumberFormatType.AUTO)
            assertTrue("Expected HP 1840 number match, got $hpResult", hpResult.isDetected && hpResult.numberDetected == 1840.0)
            val critResult = detector.detectNumber(Rect(475, 1700, 585, 1740), 80, NumberFormatType.DOT_DECIMAL)
            assertTrue("Expected CRIT 24.5 number match, got $critResult", critResult.isDetected && critResult.numberDetected != null && abs(critResult.numberDetected!! - 24.5) < 0.01)

            val deployRect = Rect(64, 1835, 480, 1945)
            val retreatRect = Rect(540, 1835, 980, 1945)
            val deployCrop = cropBitmap(screen06, deployRect)
            try {
                assertTrue(
                    detector.detectImage(
                        conditionBitmap = deployCrop,
                        conditionWidth = deployRect.width(),
                        conditionHeight = deployRect.height(),
                        detectionArea = Rect(40, 1820, 1040, 1970),
                        threshold = 12,
                    ).isDetected,
                )
                assertFalse(
                    detector.detectImage(
                        conditionBitmap = deployCrop,
                        conditionWidth = deployRect.width(),
                        conditionHeight = deployRect.height(),
                        detectionArea = retreatRect,
                        threshold = 12,
                    ).isDetected,
                )
            } finally {
                deployCrop.recycle()
            }

            assertTrue(detector.detectColor(Color.rgb(98, 118, 84), Rect(80, 1850, 120, 1920), 5).isDetected)
            assertFalse(detector.detectColor(Color.rgb(98, 118, 84), Rect(560, 1850, 620, 1920), 5).isDetected)
        }
    }

    @Test
    fun noisyBackgroundSearchExcludesLowConfidenceStrayLetterCandidates() {
        withFixtureBitmap("03_contrast_colors_backgrounds.png") { _ ->
            val gradientAndNoisyPanelRoi = Rect(16, 1070, 1040, 1580)
            val result = assertTextMatch(gradientAndNoisyPanelRoi, "NOISY BACKGROUND TAP HERE", 85)
            assertTrue(
                "Expected no blank candidates in $gradientAndNoisyPanelRoi, got: ${result.ocrCandidates}",
                result.ocrCandidates.none { it.text.isBlank() },
            )
            assertTextMatch(gradientAndNoisyPanelRoi, "DARK TEXT ON GRADIENT 01234", 85)
            assertTextMatch(gradientAndNoisyPanelRoi, "OUTLINED ON NOISE 9,876", 85)
            assertTextMatch(gradientAndNoisyPanelRoi, "UNSTROKED SMALL Lv.42", 80)

            // Noisy checkerboard must not hallucinate a single stray letter condition match.
            val strayMatch = detector.detectText("F", latinModelId, Rect(24, 1300, 1020, 1580), 80)
            assertFalse("Checkerboard noise must not trigger single-letter 'F' match: $strayMatch", strayMatch.isDetected)
        }
    }

    @Test
    fun zeroScoreOcrSearchSuppressesFallbackBoundsWhileReportingCandidates() {
        withFixtureBitmap("01_sizes_weights_fonts.png") { _ ->
            val roi = Rect(36, 875, 920, 1000)
            val result = detector.detectText("Unmatched Query ZZZ", latinModelId, roi, 80)

            assertFalse("Zero-score query must not be detected", result.isDetected)
            assertEquals(0.0, result.confidenceRate, 0.0001)
            assertEquals("Zero-score query must not emit fallback bounding size", Point(0, 0), result.size)
            assertFalse("Expected fallback recognized text for inspection", result.recognizedText.isNullOrEmpty())
            assertTrue("Expected OCR candidates to be populated for inspection", result.ocrCandidates.isNotEmpty())
            result.ocrCandidates.forEach { candidate ->
                assertTrue("Candidate $candidate outside $roi", roi.contains(candidate.bounds))
                assertTrue("Expected normalized recognition confidence, got ${candidate.recognitionConfidence}", candidate.recognitionConfidence in 0.0..1.0)
                assertEquals(0.0, candidate.matchScore, 0.0001)
            }
        }
    }

    private fun assertTextMatch(roi: Rect, expectedText: String, threshold: Int): DetectionResult {
        val result = detector.detectText(
            conditionText = expectedText,
            recognitionModelId = latinModelId,
            detectionArea = roi,
            threshold = threshold,
        )
        assertTrue(
            "Expected '$expectedText' inside $roi (threshold=$threshold), " +
                "got recognized='${result.recognizedText}' conf=${result.confidenceRate} candidates=${result.ocrCandidates}",
            result.isDetected,
        )
        assertTrue("Expected normalized confidence 0..1, got ${result.confidenceRate}", result.confidenceRate in 0.0..1.0)
        result.ocrCandidates.forEach { candidate ->
            assertTrue("Candidate ${candidate.bounds} extends outside $roi", roi.contains(candidate.bounds))
            assertTrue("Candidate confidence out of 0..1: ${candidate.recognitionConfidence}", candidate.recognitionConfidence in 0.0..1.0)
            assertTrue("Candidate matchScore out of 0..100: ${candidate.matchScore}", candidate.matchScore in 0.0..100.0)
        }
        return result
    }

    private inline fun withFixtureBitmap(name: String, block: (Bitmap) -> Unit) {
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val decoded = context.assets.open("fixtures/$name").use { stream ->
            BitmapFactory.decodeStream(stream, null, options)
        } ?: error("Failed to decode fixture asset fixtures/$name")
        val screen = if (decoded.config == Bitmap.Config.ARGB_8888) {
            decoded
        } else {
            decoded.copy(Bitmap.Config.ARGB_8888, false).also { decoded.recycle() }
        }
        detector.setScreenBitmap(screen, name)
        try {
            block(screen)
        } finally {
            detector.releaseScreenBitmap(screen)
            screen.recycle()
        }
    }

    private fun cropBitmap(source: Bitmap, rect: Rect): Bitmap =
        Bitmap.createBitmap(source, rect.left, rect.top, rect.width(), rect.height())

    private fun assertNearPoint(expected: Point, actual: Point, delta: Int) {
        assertTrue(
            "Expected position near $expected (±$delta), got $actual",
            abs(expected.x - actual.x) <= delta && abs(expected.y - actual.y) <= delta,
        )
    }

    private inline fun measureMs(block: () -> Unit): Long {
        val start = SystemClock.elapsedRealtime()
        block()
        return SystemClock.elapsedRealtime() - start
    }

    private companion object {
        const val TAG = "DetectionFixtureTests"
        val PLAY_NOW_BUTTON_RECT = Rect(56, 959, 500, 1069)
        val CLAIM_250_BUTTON_RECT = Rect(540, 959, 1024, 1069)
    }
}
