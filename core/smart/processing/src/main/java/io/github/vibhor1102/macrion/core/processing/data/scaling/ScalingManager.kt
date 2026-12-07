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
package io.github.vibhor1102.macrion.core.processing.data.scaling

import android.graphics.Point
import android.graphics.Rect
import android.util.Log
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.IN_AREA
import io.github.vibhor1102.macrion.core.domain.model.WHOLE_SCREEN
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import javax.inject.Inject
import kotlin.math.max

class ScalingManager @Inject constructor() {

    private val conditionScalingInfo: MutableMap<Identifier, ScreenConditionScalingInfo> = mutableMapOf()

    private var detectionQuality: Double = QUALITY_MAX
    private var scalingRatio: Double = 1.0


    internal fun startScaling(displaySize: Point, quality: Double, screenEvents: List<ScreenEvent>): Point {
        detectionQuality = quality
        return refreshScaling(displaySize, screenEvents.flatMap { it.conditions })
    }

    internal fun refreshScaling(displaySize: Point): Point =
        refreshScaling(displaySize, conditionScalingInfo.values.map { it.screenCondition })

    internal fun stopScaling() {
        detectionQuality = QUALITY_MAX
        scalingRatio = 1.0
        conditionScalingInfo.clear()
    }

    internal fun getScreenConditionScalingInfo(imageCondition: ScreenCondition): ScreenConditionScalingInfo? =
        conditionScalingInfo[imageCondition.id]

    internal fun scaleUpDetectionResult(result: Point): Point =
        result.scaleUp()

    internal fun scaleUpDetectionArea(result: Rect): Rect =
        result.scale(scalingRatio.inverseScalingRatio())


    private fun refreshScaling(displaySize: Point, screenConditions: List<ScreenCondition>): Point {
        val biggestScreenSideSize = max(displaySize.x, displaySize.y)

        scalingRatio =
            if (biggestScreenSideSize <= detectionQuality) 1.0
            else detectionQuality / biggestScreenSideSize

        val scaledScreenSize = displaySize.scaleDown()
        val displayBounds = displaySize.toArea()
        val scaledBounds = scaledScreenSize.toArea()
        conditionScalingInfo.clear()

        screenConditions.forEach { condition ->
            conditionScalingInfo[condition.id] = when (condition) {
                is ScreenCondition.Color -> ScreenConditionScalingInfo.Color(
                    condition, condition.detectionArea.scaleDownWithin(displayBounds, scaledBounds),
                )
                is ScreenCondition.Image -> condition.toImageScalingInfo(scaledBounds)
                is ScreenCondition.Number -> ScreenConditionScalingInfo.Number(
                    condition, condition.detectionArea.scaleDownWithin(displayBounds, scaledBounds),
                )
                is ScreenCondition.Text -> ScreenConditionScalingInfo.Text(
                    condition, condition.detectionArea.scaleDownWithin(displayBounds, scaledBounds),
                )
            }
        }

        Log.i(TAG, "Scaling refreshed for ${screenConditions.size} conditions: ratio=$scalingRatio, " +
            "screenSize=$displaySize, scaledScreenSize=$scaledScreenSize")
        return scaledScreenSize
    }

    private fun ScreenCondition.Image.toImageScalingInfo(bounds: Rect): ScreenConditionScalingInfo.Image {
        val scaledArea = area.scaleDown()
        // A valid template must still have pixels when the user lowers detection quality.
        val scaledImageArea = if (!area.isEmpty && scaledArea.isEmpty) {
            Rect(
                scaledArea.left,
                scaledArea.top,
                max(scaledArea.right, scaledArea.left + 1),
                max(scaledArea.bottom, scaledArea.top + 1),
            )
        } else scaledArea
        return ScreenConditionScalingInfo.Image(
            screenCondition = this,
            imageArea = scaledImageArea,
            detectionArea = when (detectionType) {
                EXACT -> scaledImageArea.grow(bounds)
                WHOLE_SCREEN -> bounds
                IN_AREA -> detectionArea?.scaleDown()?.grow(bounds)
                    ?: throw IllegalArgumentException("Invalid IN_AREA condition, no area defined")
                else -> throw IllegalArgumentException("Unexpected detection type")
            },
        )
    }

    private fun Rect.scaleDownWithin(displayBounds: Rect, scaledBounds: Rect): Rect {
        val scaled = scaleDown().coerceIn(scaledBounds)
        if (!scaled.isEmpty || isEmpty || scaledBounds.isEmpty || !Rect.intersects(this, displayBounds)) return scaled

        // Rounding can erase a small valid region or move its origin to the far screen edge.
        val left = scaled.left.coerceAtMost(scaledBounds.right - 1)
        val top = scaled.top.coerceAtMost(scaledBounds.bottom - 1)
        return Rect(left, top, max(scaled.right, left + 1), max(scaled.bottom, top + 1))
    }

    private fun Point.scaleDown(): Point = scale(scalingRatio)
    private fun Point.scaleUp(): Point = scale(scalingRatio.inverseScalingRatio())
    private fun Rect.scaleDown(): Rect = scale(scalingRatio)
    private fun Double.inverseScalingRatio(): Double = 1.0 / this
}

private const val QUALITY_MAX = 10000.0
private const val TAG = "ScalingManager"