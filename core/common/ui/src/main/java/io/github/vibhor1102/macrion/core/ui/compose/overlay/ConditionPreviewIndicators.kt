/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.ui.compose.overlay

import android.graphics.Color as AndroidColor
import android.graphics.Paint as AndroidPaint
import android.graphics.Rect as AndroidRect
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize

import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ColorConditionDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ImageConditionBriefRenderingType
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ImageConditionDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.TextConditionDescription

import kotlin.math.max
import kotlin.math.min

internal fun DrawScope.drawImageConditionIndicator(
    description: ImageConditionDescription,
    displayConfig: DisplayConfig,
    thicknessPx: Float,
    cornerRadiusPx: Float,
    primaryColor: Color,
    backgroundColor: Color,
    cache: OverlayDrawFrameCache? = null,
) {
    val pos = description.conditionPosition
    val bitmap = description.conditionBitmap

    when (description.conditionDetectionType) {
        ImageConditionBriefRenderingType.WHOLE_SCREEN -> {
            drawDisplayBorder(displayConfig, primaryColor, thicknessPx)
            if (bitmap != null) {
                val left = (size.width.toInt() - pos.width()) / 2
                val top = (size.height.toInt() - pos.height()) / 2
                drawImage(
                    image = cache?.getOrWrapImageBitmap(bitmap) ?: bitmap.asImageBitmap(),
                    dstOffset = IntOffset(left, top),
                    dstSize = IntSize(pos.width(), pos.height()),
                )
            }
        }

        ImageConditionBriefRenderingType.AREA, ImageConditionBriefRenderingType.EXACT -> {
            val detectionArea = description.conditionDetectionArea ?: return
            val holeRect = Rect(
                detectionArea.left.toFloat(),
                detectionArea.top.toFloat(),
                detectionArea.right.toFloat(),
                detectionArea.bottom.toFloat(),
            )
            val fullPath = (cache?.conditionHolePath?.apply { rewind() } ?: Path()).apply {
                fillType = PathFillType.EvenOdd
                addRect(Rect(0f, 0f, size.width, size.height))
                addRect(holeRect)
            }
            drawPath(fullPath, color = backgroundColor)

            val borderLeft = max(0f, holeRect.left - thicknessPx)
            val borderTop = max(0f, holeRect.top - thicknessPx)
            val borderRight = min(size.width, holeRect.right + thicknessPx)
            val borderBottom = min(size.height, holeRect.bottom + thicknessPx)

            drawRoundRect(
                color = primaryColor,
                topLeft = Offset(borderLeft, borderTop),
                size = Size(borderRight - borderLeft, borderBottom - borderTop),
                cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx),
                style = Stroke(width = thicknessPx),
            )

            if (bitmap != null) {
                val imageOffset = if (description.conditionDetectionType == ImageConditionBriefRenderingType.AREA) {
                    val offsetX = (detectionArea.width() - pos.width()) / 2
                    val offsetY = (detectionArea.height() - pos.height()) / 2
                    IntOffset(detectionArea.left + offsetX, detectionArea.top + offsetY)
                } else {
                    IntOffset(pos.left, pos.top)
                }
                drawImage(
                    image = cache?.getOrWrapImageBitmap(bitmap) ?: bitmap.asImageBitmap(),
                    dstOffset = imageOffset,
                    dstSize = IntSize(pos.width(), pos.height()),
                )
            }
        }
    }
}

internal fun DrawScope.drawColorConditionIndicator(
    description: ColorConditionDescription,
    primaryColor: Color,
) {
    val pos = description.conditionPosition
    // Horizontal line
    drawLine(
        color = primaryColor,
        start = Offset(0f, pos.y),
        end = Offset(size.width, pos.y),
        strokeWidth = 5f,
    )
    // Vertical line
    drawLine(
        color = primaryColor,
        start = Offset(pos.x, 0f),
        end = Offset(pos.x, size.height),
        strokeWidth = 5f,
    )
}

internal fun DrawScope.drawTextConditionIndicator(
    description: TextConditionDescription,
    thicknessPx: Float,
    cornerRadiusPx: Float,
    primaryColor: Color,
    backgroundColor: Color,
    cache: OverlayDrawFrameCache? = null,
) {
    val detectionArea = description.conditionDetectionArea
    val holeRect = Rect(
        detectionArea.left.toFloat(),
        detectionArea.top.toFloat(),
        detectionArea.right.toFloat(),
        detectionArea.bottom.toFloat(),
    )
    val fullPath = (cache?.conditionHolePath?.apply { rewind() } ?: Path()).apply {
        fillType = PathFillType.EvenOdd
        addRect(Rect(0f, 0f, size.width, size.height))
        addRect(holeRect)
    }
    drawPath(fullPath, color = backgroundColor)

    val borderLeft = max(0f, holeRect.left - thicknessPx)
    val borderTop = max(0f, holeRect.top - thicknessPx)
    val borderRight = min(size.width, holeRect.right + thicknessPx)
    val borderBottom = min(size.height, holeRect.bottom + thicknessPx)
    val borderSize = Size(borderRight - borderLeft, borderBottom - borderTop)

    val text = description.conditionText
    if (text.isNotEmpty()) {
        // Vertical gradient behind text
        drawRoundRect(
            brush = cache?.getOrCreateTextVerticalGradient(borderTop, borderBottom)
                ?: Brush.verticalGradient(
                    colors = listOf(Color.Transparent, Color(0xA0, 0x00, 0x00, 0x00), Color.Transparent),
                    startY = borderTop,
                    endY = borderBottom,
                ),
            topLeft = Offset(borderLeft, borderTop),
            size = borderSize,
            cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx),
        )
    }

    drawRoundRect(
        color = primaryColor,
        topLeft = Offset(borderLeft, borderTop),
        size = borderSize,
        cornerRadius = CornerRadius(cornerRadiusPx, cornerRadiusPx),
        style = Stroke(width = thicknessPx),
    )

    if (text.isNotEmpty()) {
        val margin = 8f + thicknessPx / 2f
        val maxWidth = borderSize.width - 2 * margin
        val maxHeight = borderSize.height - 2 * margin
        if (maxWidth > 0f && maxHeight > 0f) {
            drawIntoCanvas { canvas ->
                val textPaint = (cache?.getTextConditionPaint() ?: AndroidPaint().apply {
                    isAntiAlias = true
                    color = AndroidColor.WHITE
                    textAlign = AndroidPaint.Align.CENTER
                }).apply {
                    textSize = 48f
                }
                val bounds = cache?.getTextConditionBounds() ?: AndroidRect()
                textPaint.getTextBounds(text, 0, text.length, bounds)

                val widthScale = maxWidth / bounds.width().coerceAtLeast(1)
                val heightScale = maxHeight / bounds.height().coerceAtLeast(1)
                val scale = min(1f, min(widthScale, heightScale))

                textPaint.textSize = 48f * scale
                val textX = borderLeft + borderSize.width / 2f
                val textY = (borderTop + borderSize.height / 2f) - (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.nativeCanvas.drawText(text, textX, textY, textPaint)
            }
        }
    }
}
