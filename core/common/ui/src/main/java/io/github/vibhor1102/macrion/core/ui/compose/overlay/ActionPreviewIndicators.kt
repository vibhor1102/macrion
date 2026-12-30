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

import android.graphics.Paint as AndroidPaint
import android.graphics.PointF
import android.graphics.Typeface
import android.graphics.PathMeasure
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import io.github.vibhor1102.macrion.core.base.gesture.combinedStrokeEndTime
import io.github.vibhor1102.macrion.core.ui.views.itembrief.ItemBriefDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ActionCarouselDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.DefaultDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.NumberedActionPreview
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SplitDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription

import kotlin.math.acos
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal fun childProgress(timeMs: Float, startMs: Long, durationMs: Long): Float? {
    val endMs = combinedStrokeEndTime(durationMs, startMs) ?: return null
    if (timeMs < startMs || timeMs >= endMs) return null
    return ((timeMs - startMs) / durationMs).coerceIn(0f, 1f)
}

/** Spread only numbers at identical targets; the rings and precision dots stay on their exact coordinates. */
internal fun calculateLabelAngles(description: ActionCarouselDescription): Map<Pair<Int, Offset>, Float> {
    val markers = description.previews.flatMap { preview ->
        preview.description.markerPositions().map { preview.order to it }
    }.distinct()
    return markers.groupBy { it.second }.values.flatMap { atPosition ->
        val spacing = min(47f, 340f / (atPosition.size - 1).coerceAtLeast(1))
        atPosition.mapIndexed { index, marker ->
            marker to (index - (atPosition.size - 1) / 2f) * spacing
        }
    }.toMap()
}

private fun ItemBriefDescription.markerPositions(): List<Offset> = when (this) {
    is ClickDescription -> position?.let { listOf(Offset(it.x, it.y)) }.orEmpty()
    is SwipeDescription -> numberBadgeTargets().map { Offset(it.x, it.y) }
    is SplitDescription -> subDescriptions.flatMap { it.markerPositions() }
    else -> emptyList()
}

private const val INACTIVE_PREVIEW_STROKE_ALPHA = 0.6f
private fun SwipeDescription.numberBadgeTargets(): List<PointF> =
    if (path?.isCurved == true) listOfNotNull(from) else listOfNotNull(from, to)

internal enum class IndicatorPass { ALL, BACKGROUND, FOREGROUND }

internal fun DrawScope.drawNumberedActionPreview(
    preview: NumberedActionPreview,
    isFocused: Boolean,
    animate: Boolean,
    clickScale: Float,
    swipeProgress: Float,
    simultaneousTime: Float,
    outerRadiusPx: Float,
    innerRadiusPx: Float,
    thicknessPx: Float,
    primaryColor: Color,
    secondaryColor: Color,
    innerColor: Color,
    backgroundColor: Color,
    showTouchLocations: Boolean = true,
    pass: IndicatorPass = IndicatorPass.ALL,
    cache: OverlayDrawFrameCache? = null,
) {
    val ringColor = if (isFocused) primaryColor else primaryColor.copy(alpha = INACTIVE_PREVIEW_STROKE_ALPHA)
    val markerColor = if (isFocused) innerColor else innerColor.copy(alpha = INACTIVE_PREVIEW_STROKE_ALPHA)
    val ringThickness = if (isFocused) thicknessPx else thicknessPx * 0.65f
    val hazeColor = if (isFocused) backgroundColor else backgroundColor.copy(alpha = backgroundColor.alpha * 0.6f)
    when (val action = preview.description) {
        is ClickDescription -> drawClickIndicator(
            description = action,
            showTouchLocation = showTouchLocations,
            scale = if (animate) clickScale else 1f,
            outerRadiusPx = outerRadiusPx,
            innerRadiusPx = innerRadiusPx,
            thicknessPx = ringThickness,
            primaryColor = ringColor,
            innerColor = markerColor,
            backgroundColor = hazeColor,
            pass = pass,
            cache = cache,
        )
        is SwipeDescription -> if (showTouchLocations) drawSwipeIndicator(
            description = action,
            progress = if (animate) swipeProgress else null,
            outerRadiusPx = outerRadiusPx,
            innerRadiusPx = innerRadiusPx,
            thicknessPx = ringThickness,
            primaryColor = ringColor,
            secondaryColor = if (isFocused) secondaryColor else secondaryColor.copy(alpha = INACTIVE_PREVIEW_STROKE_ALPHA),
            innerColor = markerColor,
            backgroundColor = hazeColor,
            isFocused = isFocused,
            pass = pass,
            cache = cache,
        )
        is SplitDescription -> action.subDescriptions.forEach { child ->
            when (child) {
                is ClickDescription -> drawClickIndicator(
                    description = child,
                    showTouchLocation = showTouchLocations,
                    scale = if (animate && childProgress(simultaneousTime, child.startOffsetMs, child.pressDurationMs) != null) 0.75f else 1f,
                    outerRadiusPx = outerRadiusPx,
                    innerRadiusPx = innerRadiusPx,
                    thicknessPx = ringThickness,
                    primaryColor = ringColor,
                    innerColor = markerColor,
                    backgroundColor = hazeColor,
                    pass = pass,
                    cache = cache,
                )
                is SwipeDescription -> if (showTouchLocations) drawSwipeIndicator(
                    description = child,
                    progress = if (animate) childProgress(simultaneousTime, child.startOffsetMs, child.swipeDurationMs) else null,
                    outerRadiusPx = outerRadiusPx,
                    innerRadiusPx = innerRadiusPx,
                    thicknessPx = ringThickness,
                    primaryColor = ringColor,
                    secondaryColor = if (isFocused) secondaryColor else secondaryColor.copy(alpha = INACTIVE_PREVIEW_STROKE_ALPHA),
                    innerColor = markerColor,
                    backgroundColor = hazeColor,
                    isFocused = isFocused,
                    pass = pass,
                    cache = cache,
                )
                else -> Unit
            }
        }
        else -> Unit
    }
}

internal fun DrawScope.drawClickIndicator(
    description: ClickDescription,
    showTouchLocation: Boolean = true,
    scale: Float,
    outerRadiusPx: Float,
    innerRadiusPx: Float,
    thicknessPx: Float,
    primaryColor: Color,
    innerColor: Color,
    backgroundColor: Color,
    pass: IndicatorPass = IndicatorPass.ALL,
    cache: OverlayDrawFrameCache? = null,
) {
    val bitmap = description.imageConditionBitmap
    val pos = if (bitmap != null) {
        val left = ((size.width - bitmap.width) / 2).toInt()
        val top = ((size.height - bitmap.height) / 2).toInt()
        if (pass != IndicatorPass.FOREGROUND) {
            drawImage(
                image = cache?.getOrWrapImageBitmap(bitmap) ?: bitmap.asImageBitmap(),
                dstOffset = IntOffset(left, top),
                dstSize = IntSize(bitmap.width, bitmap.height),
            )
        }
        Offset(size.width / 2f, size.height / 2f)
    } else {
        description.position?.let { Offset(it.x, it.y) }
    } ?: return

    if (!showTouchLocation) return

    val animatedRadius = outerRadiusPx * scale

    // Keep the glow's drawing area fixed so the shrinking ring cannot clip its gradient.
    if (pass != IndicatorPass.FOREGROUND) drawCircle(
        brush = cache?.getOrCreateRadialGlow(pos, outerRadiusPx * 1.75f, backgroundColor)
            ?: Brush.radialGradient(
                colors = listOf(backgroundColor, Color.Transparent),
                center = pos,
                radius = outerRadiusPx * 1.75f,
            ),
        radius = outerRadiusPx * 2f,
        center = pos,
    )

    if (pass == IndicatorPass.BACKGROUND) return

    // Outer stroke circle
    drawCircle(
        color = primaryColor,
        radius = animatedRadius,
        center = pos,
        style = Stroke(width = thicknessPx),
    )

    // Inner dot
    drawCircle(
        color = innerColor,
        radius = innerRadiusPx,
        center = pos,
        style = Fill,
    )
}

internal fun DrawScope.drawSwipeIndicator(
    description: SwipeDescription,
    progress: Float?,
    outerRadiusPx: Float,
    innerRadiusPx: Float,
    thicknessPx: Float,
    primaryColor: Color,
    secondaryColor: Color,
    innerColor: Color,
    backgroundColor: Color,
    isFocused: Boolean = true,
    pass: IndicatorPass = IndicatorPass.ALL,
    cache: OverlayDrawFrameCache? = null,
) {
    val from = description.from?.let { Offset(it.x, it.y) }
    val to = description.to?.let { Offset(it.x, it.y) }
    val curved = description.path?.isCurved == true
    val endRingRadius = if (curved) outerRadiusPx * 0.55f else outerRadiusPx
    val endDotRadius = if (curved) innerRadiusPx * 0.72f else innerRadiusPx

    if (from == null && to == null) return

    from?.let { p ->
        if (pass != IndicatorPass.FOREGROUND) drawCircle(
            brush = cache?.getOrCreateRadialGlow(p, outerRadiusPx * 1.75f, backgroundColor)
                ?: Brush.radialGradient(
                    colors = listOf(backgroundColor, Color.Transparent),
                    center = p,
                    radius = outerRadiusPx * 1.75f,
                ),
            radius = outerRadiusPx * 2f,
            center = p,
        )
    }

    to?.let { p ->
        val glowRadius = if (curved) outerRadiusPx * 1.25f else outerRadiusPx * 1.75f
        if (pass != IndicatorPass.FOREGROUND) drawCircle(
            brush = cache?.getOrCreateRadialGlow(p, glowRadius, backgroundColor)
                ?: Brush.radialGradient(
                    colors = listOf(backgroundColor, Color.Transparent),
                    center = p,
                    radius = glowRadius,
                ),
            radius = outerRadiusPx * 2f,
            center = p,
        )
    }

    if (pass == IndicatorPass.BACKGROUND) return

    if (from != null && to != null) {
        val compiledSwipe = cache?.getOrCompileSwipe(description, from, to)
        val androidPath = if (compiledSwipe == null) {
            buildSwipeAndroidPath(description, from, to)
        } else null
        drawPath(
            path = compiledSwipe?.composePath ?: androidPath!!.asComposePath(),
            color = if (isFocused) innerColor else innerColor.copy(alpha = INACTIVE_PREVIEW_STROKE_ALPHA),
            style = Stroke(width = innerRadiusPx / 2f),
        )

        // Draw handles in path order so an overlapping later node is visibly on top.
        from.let { center ->
            drawCircle(primaryColor, outerRadiusPx, center, style = Stroke(width = thicknessPx))
            drawCircle(innerColor, innerRadiusPx, center)
        }

        if (isFocused) description.path?.nodes?.drop(1)?.dropLast(1)?.forEach { node ->
            val center = Offset(node.position.x, node.position.y)
            drawCircle(primaryColor.copy(alpha = 0.8f), outerRadiusPx * 0.38f, center,
                style = Stroke(width = thicknessPx * 0.6f))
            drawCircle(innerColor, innerRadiusPx * 0.72f, center)
        }

        to.let { center ->
            drawCircle(secondaryColor, endRingRadius, center,
                style = Stroke(width = if (curved) thicknessPx * 0.7f else thicknessPx))
            drawCircle(innerColor, endDotRadius, center)
        }

        if (progress != null) {
            val animPos = if (compiledSwipe != null) {
                compiledSwipe.samplePosition(progress)
            } else {
                val measure = PathMeasure(androidPath!!, false)
                val position = FloatArray(2)
                if (measure.length > 0f && measure.getPosTan(measure.length * progress.coerceIn(0f, 1f), position, null)) {
                    Offset(position[0], position[1])
                } else null
            }
            if (animPos != null) {
                drawCircle(
                    color = innerColor,
                    radius = innerRadiusPx * 2f,
                    center = animPos,
                    style = Fill,
                )
                drawCircle(
                    color = backgroundColor,
                    radius = innerRadiusPx * 2f,
                    center = animPos,
                    style = Stroke(width = innerRadiusPx * 0.75f),
                )
            }
        }
    } else {
        from?.let { center ->
            drawCircle(primaryColor, outerRadiusPx, center, style = Stroke(width = thicknessPx))
            drawCircle(innerColor, innerRadiusPx, center)
        }
        to?.let { center ->
            drawCircle(secondaryColor, endRingRadius, center,
                style = Stroke(width = if (curved) thicknessPx * 0.7f else thicknessPx))
            drawCircle(innerColor, endDotRadius, center)
        }
    }
}

internal data class ActionNumberBadge(val order: Int, val center: Offset, val isFocused: Boolean)

internal val actionNumberBadgeRadius = 11.dp

private fun DrawScope.numberBadgeStrokeWidth(isFocused: Boolean): Float =
    (if (isFocused) 2.dp else 1.5.dp).toPx()

internal fun DrawScope.actionNumberBadges(
    description: ItemBriefDescription,
    order: Int,
    isFocused: Boolean,
    animate: Boolean,
    clickScale: Float,
    simultaneousTime: Float,
    outerRadiusPx: Float,
    labelAngles: Map<Pair<Int, Offset>, Float>,
): List<ActionNumberBadge> {
    fun badgeAt(target: Offset, radius: Float): ActionNumberBadge {
        val badgeRadius = actionNumberBadgeRadius.toPx()
        val preferredDegrees = labelAngles[order to target] ?: 0f
        val preferredAngle = Math.toRadians(preferredDegrees.toDouble())
        val anglesAtTarget = labelAngles.filterKeys { it.second == target }.values
        val spacing = Math.toRadians(min(47f, 340f / (anglesAtTarget.size - 1).coerceAtLeast(1)).toDouble())
        fun sideFor(degrees: Float) = when {
            degrees < 0f -> -1.0
            degrees > 0f -> 1.0
            target.x > size.width / 2f -> -1.0
            else -> 1.0
        }
        val side = sideFor(preferredDegrees)
        val rankOnSide = anglesAtTarget.count { sideFor(it) == side && abs(it) < abs(preferredDegrees) }
        // Rotate labels away from the clipped top edge while keeping their angular spacing.
        // This also moves continuously with an animated click ring instead of jumping below it.
        val topClearance = if (radius > 0f && target.y - radius < badgeRadius) {
            acos(((target.y - badgeRadius) / radius).coerceIn(-1f, 1f).toDouble())
        } else 0.0
        val angle = (side * max(abs(preferredAngle), topClearance + rankOnSide * spacing))
            .coerceIn(-Math.PI, Math.PI)
        val ringX = target.x + radius * sin(angle).toFloat()
        val ringY = target.y - radius * cos(angle).toFloat()
        return ActionNumberBadge(order, Offset(
            x = ringX.coerceIn(badgeRadius, (size.width - badgeRadius).coerceAtLeast(badgeRadius)),
            y = ringY.coerceIn(badgeRadius, (size.height - badgeRadius).coerceAtLeast(badgeRadius)),
        ), isFocused)
    }
    return when (description) {
        is ClickDescription -> {
            val target = if (description.imageConditionBitmap != null) Offset(size.width / 2f, size.height / 2f)
                else description.position?.let { Offset(it.x, it.y) }
            listOfNotNull(target?.let { badgeAt(it, outerRadiusPx * if (animate) clickScale else 1f) })
        }
        is SwipeDescription -> description.numberBadgeTargets()
            .map { badgeAt(Offset(it.x, it.y), outerRadiusPx) }
        is SplitDescription -> description.subDescriptions.flatMap { child ->
            val childScale = if (animate && child is ClickDescription &&
                childProgress(simultaneousTime, child.startOffsetMs, child.pressDurationMs) != null) 0.75f else 1f
            actionNumberBadges(child, order, isFocused, animate, childScale, simultaneousTime,
                outerRadiusPx, labelAngles)
        }
        else -> emptyList()
    }
}

internal fun DrawScope.drawActionNumber(
    badge: ActionNumberBadge,
    badgeColor: Color,
    cache: OverlayDrawFrameCache? = null,
) {
    val badgeRadius = actionNumberBadgeRadius.toPx()
    drawCircle(
        color = badgeColor,
        radius = badgeRadius,
        center = badge.center,
        style = Stroke(width = numberBadgeStrokeWidth(badge.isFocused)),
    )

    if (cache != null) {
        val baseTextSizePx = 16.sp.toPx().coerceAtMost(badgeRadius * 1.5f)
        val availableWidth = badgeRadius * 2f - 5.dp.toPx()
        val metrics = cache.getOrMeasureBadgeText(
            order = badge.order,
            isFocused = badge.isFocused,
            baseTextSizePx = baseTextSizePx,
            availableWidthPx = availableWidth,
        )
        val textPaint = cache.getBadgePaint(badge.isFocused, badgeColor.toArgb(), metrics.textSizePx)
        drawIntoCanvas { canvas ->
            canvas.nativeCanvas.drawText(
                metrics.text,
                badge.center.x,
                badge.center.y + metrics.baselineOffsetY,
                textPaint,
            )
        }
        return
    }

    val text = badge.order.toString()
    val textPaint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
        textAlign = AndroidPaint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", if (badge.isFocused) Typeface.BOLD else Typeface.NORMAL)
        textSize = 16.sp.toPx().coerceAtMost(badgeRadius * 1.5f)
        val availableWidth = badgeRadius * 2f - 5.dp.toPx()
        val measuredWidth = measureText(text)
        if (measuredWidth > availableWidth) textSize *= availableWidth / measuredWidth
        style = AndroidPaint.Style.FILL
        color = badgeColor.toArgb()
    }
    drawIntoCanvas { canvas ->
        val baseline = badge.center.y - (textPaint.ascent() + textPaint.descent()) / 2f
        canvas.nativeCanvas.drawText(text, badge.center.x, baseline, textPaint)
    }
}

internal fun DrawScope.drawPauseIndicator(
    rotationDegrees: Float,
    outerRadiusPx: Float,
    thicknessPx: Float,
    primaryColor: Color,
    innerColor: Color,
    backgroundColor: Color,
    cache: OverlayDrawFrameCache? = null,
) {
    val center = Offset(size.width / 2f, size.height / 2f)

    drawCircle(
        brush = cache?.getOrCreateRadialGlow(center, outerRadiusPx * 1.75f, backgroundColor)
            ?: Brush.radialGradient(
                colors = listOf(backgroundColor, Color.Transparent),
                center = center,
                radius = outerRadiusPx * 1.75f,
            ),
        radius = outerRadiusPx * 2f,
        center = center,
    )

    drawCircle(
        color = primaryColor,
        radius = outerRadiusPx,
        center = center,
        style = Stroke(width = thicknessPx),
    )

    rotate(rotationDegrees, pivot = center) {
        val handLeft = center.x - 5f
        val handTop = center.y - (outerRadiusPx - thicknessPx * 1.5f)
        val handRight = center.x + 5f
        val handBottom = center.y + 5f

        drawRoundRect(
            color = innerColor,
            topLeft = Offset(handLeft, handTop),
            size = Size(handRight - handLeft, handBottom - handTop),
            cornerRadius = CornerRadius(4f, 4f),
            style = Fill,
        )
    }
}

internal fun DrawScope.drawDefaultIndicator(
    description: DefaultDescription,
    outerRadiusPx: Float,
    backgroundColor: Color,
    cache: OverlayDrawFrameCache? = null,
) {
    val center = Offset(size.width / 2f, size.height / 2f)

    drawCircle(
        brush = cache?.getOrCreateRadialGlow(center, outerRadiusPx * 1.75f, backgroundColor)
            ?: Brush.radialGradient(
                colors = listOf(backgroundColor, Color.Transparent),
                center = center,
                radius = outerRadiusPx * 1.75f,
            ),
        radius = outerRadiusPx * 2f,
        center = center,
    )

    description.icon?.let { icon ->
        drawIntoCanvas { canvas ->
            val iconSize = outerRadiusPx.toInt()
            icon.setBounds(
                center.x.toInt() - iconSize,
                center.y.toInt() - iconSize,
                center.x.toInt() + iconSize,
                center.y.toInt() + iconSize,
            )
            icon.draw(canvas.nativeCanvas)
        }
    }
}
