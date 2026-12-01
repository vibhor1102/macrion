/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.ui.compose.overlay

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ImageConditionBriefRenderingType
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ImageConditionDescription
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConditionPreviewIndicatorsTest {

    @Test
    fun wholeScreenImageCentersOnTheCurrentCanvasAfterRotation() {
        val patch = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.RED)
        }
        val description = ImageConditionDescription(
            conditionBitmap = patch,
            conditionDetectionType = ImageConditionBriefRenderingType.WHOLE_SCREEN,
            conditionPosition = Rect(1, 1, 5, 5),
            conditionDetectionArea = null,
        )

        val portrait = render(description, width = 20, height = 40, Configuration.ORIENTATION_PORTRAIT)
        val landscape = render(description, width = 40, height = 20, Configuration.ORIENTATION_LANDSCAPE)

        assertEquals(android.graphics.Color.RED, portrait.getPixel(10, 20))
        assertEquals(android.graphics.Color.RED, landscape.getPixel(20, 10))
        assertEquals(android.graphics.Color.TRANSPARENT, landscape.getPixel(10, 10))
    }

    private fun render(
        description: ImageConditionDescription,
        width: Int,
        height: Int,
        orientation: Int,
    ): Bitmap {
        val target = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        CanvasDrawScope().draw(
            density = Density(1f),
            layoutDirection = LayoutDirection.Ltr,
            canvas = Canvas(target.asImageBitmap()),
            size = Size(width.toFloat(), height.toFloat()),
        ) {
            drawImageConditionIndicator(
                description = description,
                displayConfig = DisplayConfig(Point(width, height), orientation, 0, emptyMap()),
                thicknessPx = 1f,
                cornerRadiusPx = 0f,
                primaryColor = Color.White,
                backgroundColor = Color.Black,
            )
        }
        return target
    }
}
