/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.compose.ui.geometry.Size
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.selector.SelectorController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Crops submitted to disk I/O must survive disposal of the full-frame selector. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedOverlayImageCaptureMenuTest {
    @Test
    fun `a full-frame crop remains owned by the save after the selector is destroyed`() {
        verifyCropSurvivesDisposal(Rect(0, 0, 160, 120))
    }

    @Test
    fun `a smaller crop retains exact pixels and dimensions after the selector is destroyed`() {
        verifyCropSurvivesDisposal(Rect(25, 30, 100, 90))
    }

    @Test
    fun `color capture uses the same independent full frame crop ownership`() {
        verifyCropSurvivesDisposal(Rect(0, 0, 160, 120), colorCapture = true)
    }

    @Test
    fun `color sampling can finish after its smaller crop selector is destroyed`() {
        verifyCropSurvivesDisposal(Rect(25, 30, 100, 90), colorCapture = true)
    }

    private fun verifyCropSurvivesDisposal(selection: Rect, colorCapture: Boolean = false) {
        var submittedArea: Rect? = null
        var submittedBitmap: Bitmap? = null
        var cancellations = 0
        val menu = AdvancedOverlayImageCaptureMenu(
            onRequestScreenshot = {},
            onSave = { area, bitmap -> submittedArea = area; submittedBitmap = bitmap },
            onCancelled = { cancellations++ },
            onClose = {},
            colorCapture = colorCapture,
        )
        val frame = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        val selector = menu.field<SelectorController>("selector")
        selector.onCanvasSizeChanged(Size(160f, 120f))
        selector.showCapture(frame)
        selector.setAreaSelection(selection, Rect(0, 0, 1, 1))
        menu.setField("frame", frame)

        menu.invoke("saveSelection")
        val crop = checkNotNull(submittedBitmap)
        assertNotSame("A full-frame Bitmap.createBitmap can return its input", frame, crop)
        assertEquals(selection, submittedArea)
        assertEquals(selection.width(), crop.width)
        assertEquals(selection.height(), crop.height)

        menu.invoke("onDestroy")
        assertTrue(frame.isRecycled)
        assertNull(selector.screenshot)
        assertFalse("Close must not recycle an image already submitted for saving", crop.isRecycled)
        assertEquals(Color.MAGENTA, crop.getPixel(0, 0))
        if (colorCapture) assertEquals(0xFF00FF, capturedColorRgb(crop))
        assertEquals(1, cancellations)
        crop.recycle()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> AdvancedOverlayImageCaptureMenu.field(name: String): T =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this) as T

    private fun AdvancedOverlayImageCaptureMenu.setField(name: String, value: Any) {
        javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }

    private fun AdvancedOverlayImageCaptureMenu.invoke(name: String) {
        javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(this)
    }
}
