package io.github.vibhor1102.macrion.core.detection

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ColorMatcherTests {

    @Test
    fun matchesOnlyTheSelectedPixelWithinTolerance() {
        val detector = checkNotNull(NativeDetector.newInstance())
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
            setPixel(2, 1, Color.RED)
        }
        try {
            detector.init()
            detector.setScreenBitmap(bitmap, "color-pixel")
            try {
                val redPixel = Rect(2, 1, 3, 2)
                val bluePixel = Rect(1, 1, 2, 2)
                val nearRed = Color.rgb(225, 0, 0)
                assertTrue(detector.detectColor(Color.RED, redPixel, 0).isDetected)
                assertFalse(detector.detectColor(Color.RED, bluePixel, 0).isDetected)
                assertFalse(detector.detectColor(nearRed, redPixel, 3).isDetected)
                assertTrue(detector.detectColor(nearRed, redPixel, 4).isDetected)
            } finally {
                detector.releaseScreenBitmap(bitmap)
            }
        } finally {
            detector.close()
            bitmap.recycle()
        }
    }
}
