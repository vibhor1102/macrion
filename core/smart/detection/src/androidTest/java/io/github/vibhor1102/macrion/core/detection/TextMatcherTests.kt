/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.detection

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.vibhor1102.macrion.core.detection.utils.TEST_OCR_LATIN_ID
import io.github.vibhor1102.macrion.core.detection.utils.extractTestOcrModels
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TextMatcherTests {
    private lateinit var detector: ImageDetector

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        detector = checkNotNull(NativeDetector.newInstance())
        detector.init()
        val (detectionModel, recognitionModels) = context.extractTestOcrModels()
        assertTrue(detector.loadTextDetectionModels(detectionModel, recognitionModels))
    }

    @After
    fun tearDown() {
        detector.close()
    }

    @Test
    fun detectsLargeTextWithoutClippingGlyphs() {
        val searchArea = Rect(81, 930, 999, 1170)
        val bitmap = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
                textAlign = Paint.Align.CENTER
            }
            val panelPaint = Paint().apply { color = Color.WHITE }
            for (size in listOf(48f, 72f, 120f)) {
                canvas.drawColor(Color.rgb(17, 34, 51))
                canvas.drawRect(searchArea, panelPaint)
                textPaint.textSize = size
                val baseline = searchArea.exactCenterY() - (textPaint.ascent() + textPaint.descent()) / 2f
                canvas.drawText("START ROUND", searchArea.exactCenterX(), baseline, textPaint)

                detector.setScreenBitmap(bitmap, "ocr-crop-$size")
                try {
                    val match = detector.detectText("START ROUND", TEST_OCR_LATIN_ID, searchArea, 90)
                    assertTrue("Expected a match at ${size}px, got ${match.confidenceRate}%", match.isDetected)
                    assertTrue(searchArea.contains(match.position.x, match.position.y))
                    assertFalse(detector.detectText("ROUND OVER", TEST_OCR_LATIN_ID, searchArea, 90).isDetected)
                } finally {
                    detector.releaseScreenBitmap(bitmap)
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun onePixelWideSearchInTallFrameReturnsNoMatch() {
        val bitmap = Bitmap.createBitmap(32, 1200, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            detector.setScreenBitmap(bitmap, "ocr-thin-search")
            try {
                assertFalse(detector.detectText("START", TEST_OCR_LATIN_ID, Rect(8, 0, 9, 1200), 90).isDetected)
            } finally {
                detector.releaseScreenBitmap(bitmap)
            }
        } finally {
            bitmap.recycle()
        }
    }
}
