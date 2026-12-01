/*
 * Copyright (C) 2026 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.selector

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class SelectorControllerTest {

    @Test
    fun cropComesFromTheRegionDrawnUnderTheSelection() {
        val controller = SelectorController(hasCapture = true)
        controller.onCanvasSizeChanged(Size(400f, 600f))
        controller.showCapture(Bitmap.createBitmap(800, 1200, Bitmap.Config.ARGB_8888))
        controller.transformCapture(Offset(100f, 150f), 1f, Offset.Zero)
        controller.setAreaSelection(Rect(50, 100, 200, 300), Rect())

        val (area, crop) = controller.getCaptureSelection()

        assertEquals(Rect(0, 0, 200, 300), area)
        assertEquals(area.width(), crop.width)
        assertEquals(area.height(), crop.height)
    }

    @Test
    fun resizingCanvasPreservesTheSelectedBitmapRegion() {
        val controller = SelectorController(hasCapture = true)
        controller.onCanvasSizeChanged(Size(400f, 600f))
        controller.showCapture(Bitmap.createBitmap(800, 1200, Bitmap.Config.ARGB_8888))
        controller.setAreaSelection(Rect(100, 150, 300, 450), Rect())

        controller.onCanvasSizeChanged(Size(600f, 400f))

        assertEquals(Rect(150, 100, 450, 300), controller.getAreaSelection())
        assertEquals(Rect(200, 300, 600, 900), controller.getCaptureSelection().first)
    }

    @Test
    fun screenshotBeforeLayoutBecomesSelectableOnceCanvasIsMeasured() {
        val controller = SelectorController(hasCapture = true)
        controller.showCapture(Bitmap.createBitmap(800, 1200, Bitmap.Config.ARGB_8888))
        assertFalse(controller.isValid)

        controller.onCanvasSizeChanged(Size(400f, 600f))

        assertTrue(controller.isValid)
        assertEquals(Rect(0, 0, 400, 600), controller.captureDrawBounds())
    }

    @Test
    fun aRegionWithoutAnyBitmapPixelsCannotBeConfirmed() {
        val controller = SelectorController(hasCapture = true)
        controller.onCanvasSizeChanged(Size(400f, 600f))
        controller.showCapture(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
        controller.setAreaSelection(Rect(20, 40, 120, 140), Rect())

        assertFalse(controller.isValid)
    }
}
