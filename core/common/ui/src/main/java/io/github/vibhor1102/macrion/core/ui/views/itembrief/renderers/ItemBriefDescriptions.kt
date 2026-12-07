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
package io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers

import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.drawable.Drawable
import io.github.vibhor1102.macrion.core.base.gesture.SwipePath
import io.github.vibhor1102.macrion.core.base.gesture.SwipePoint
import androidx.annotation.ColorInt
import io.github.vibhor1102.macrion.core.ui.views.itembrief.ItemBriefDescription

private const val MINIMAL_CLICK_ANIMATION_DURATION_MS = 1L
private const val MINIMAL_SWIPE_ANIMATION_DURATION_MS = 250L
private const val MINIMAL_PAUSE_ANIMATION_DURATION_MS = 500L

data class ClickDescription(
    val pressDurationMs: Long = MINIMAL_CLICK_ANIMATION_DURATION_MS,
    val position: PointF? = null,
    val imageConditionBitmap: Bitmap? = null,
    val startOffsetMs: Long = 0L,
) : ItemBriefDescription

data class SwipeDescription(
    val swipeDurationMs: Long = MINIMAL_SWIPE_ANIMATION_DURATION_MS,
    val from: PointF? = null,
    val to: PointF? = null,
    val startOffsetMs: Long = 0L,
    val path: SwipePath? = null,
    /** Transient recording preview, never persisted in an action. */
    val previewTrace: List<SwipePoint>? = null,
) : ItemBriefDescription

data class PauseDescription(
    val pauseDurationMs: Long = MINIMAL_PAUSE_ANIMATION_DURATION_MS,
) : ItemBriefDescription

data class ImageConditionDescription(
    val conditionBitmap: Bitmap?,
    val conditionDetectionType: ImageConditionBriefRenderingType,
    val conditionPosition: Rect,
    /** Whole-screen previews use the canvas bounds. */
    val conditionDetectionArea: Rect?,
) : ItemBriefDescription

enum class ImageConditionBriefRenderingType {
    AREA,
    EXACT,
    WHOLE_SCREEN,
}

data class ColorConditionDescription(
    @field:ColorInt val conditionColor: Int,
    val conditionPosition: PointF,
) : ItemBriefDescription

data class TextConditionDescription(
    val conditionText: String,
    val conditionDetectionArea: Rect,
) : ItemBriefDescription

data class DefaultDescription(
    val icon: Drawable? = null,
) : ItemBriefDescription

data class SplitDescription(
    val subDescriptions: List<ItemBriefDescription> = emptyList(),
    /** Original child indexes when a preview omits children without fixed screen positions. */
    val sourceIndices: List<Int> = subDescriptions.indices.toList(),
) : ItemBriefDescription

/** Screen positions belonging to cards in an action carousel. [order] is the card's 1-based index. */
data class NumberedActionPreview(
    val order: Int,
    val description: ItemBriefDescription,
)

data class ActionCarouselDescription(
    val previews: List<NumberedActionPreview>,
    val focusedOrder: Int,
    val focusedFallback: ItemBriefDescription? = null,
) : ItemBriefDescription
