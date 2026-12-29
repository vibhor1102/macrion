/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.brief

import android.content.Context
import android.graphics.Bitmap
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.core.graphics.toPointF

import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.BriefActionPreview
import io.github.vibhor1102.macrion.core.domain.ext.DEFAULT_CONDITION_PREVIEW_MAX_PX
import io.github.vibhor1102.macrion.core.domain.ext.getConditionPreviewBitmap
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.ui.utils.createColorIndicatorDrawable
import io.github.vibhor1102.macrion.core.ui.views.itembrief.ItemBriefDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ActionCarouselDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.DefaultDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.NumberedActionPreview
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.PauseDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SplitDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action.getIconRes
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** Builds previews from one event so action positions and condition references agree. */
internal class SmartActionPreviews(
    private val context: Context,
    private val bitmapRepository: BitmapRepository,
) {
    suspend fun render(event: Event, focusedIndex: Int, showAll: Boolean): BriefActionPreview? {
        val focusedAction = event.actions.getOrNull(focusedIndex)
        val focusedOrder = focusedIndex + 1
        val spatialPreviews = if (showAll) {
            event.actions.mapIndexedNotNull { index, action ->
                action.toSpatialDescription()?.let { NumberedActionPreview(index + 1, it) }
            }
        } else emptyList()
        val description = if (spatialPreviews.size >= 2) {
            ActionCarouselDescription(
                previews = spatialPreviews,
                focusedOrder = focusedOrder,
                focusedFallback = focusedAction?.comparisonFallback(
                    event, spatialPreviews.any { it.order == focusedOrder },
                ),
            )
        } else {
            val focusedDescription = focusedAction?.toActionDescription(event) ?: return null
            when (focusedDescription) {
                is ClickDescription, is SwipeDescription, is SplitDescription -> ActionCarouselDescription(
                    previews = listOf(NumberedActionPreview(focusedOrder, focusedDescription)),
                    focusedOrder = focusedOrder,
                )
                else -> focusedDescription
            }
        }
        return BriefActionPreview(
            description = description,
            actionId = focusedAction?.id,
            strokeIds = (focusedAction as? SplitAction)?.subActions.orEmpty().map(Action::id),
        )
    }

    private suspend fun Action.comparisonFallback(event: Event, hasSpatialPreview: Boolean): ItemBriefDescription? {
        if (!hasSpatialPreview) return toActionDescription(event)
        if (this !is SplitAction) return null
        if (subActions.none { it is Click && it.positionType == Click.PositionType.ON_DETECTED_CONDITION }) return null

        val fullSplit = toActionDescription(event) as SplitDescription
        return fullSplit.subDescriptions.filterIsInstance<ClickDescription>()
            .filter { it.position == null && it.imageConditionBitmap != null }
            .takeIf { it.isNotEmpty() }
            ?.let(::SplitDescription)
    }

    private suspend fun Action.toActionDescription(event: Event): ItemBriefDescription = when (this) {
        is Click -> if (positionCounters != null) DefaultDescription(icon = ContextCompat.getDrawable(context, getIconRes())) else ClickDescription(
            // Switching to a detected-condition target can retain the former fixed position.
            // Runtime ignores it, so the preview must ignore it too.
            position = position?.takeIf { positionType == Click.PositionType.USER_SELECTED }?.toPointF(),
            pressDurationMs = pressDuration ?: 1,
            imageConditionBitmap = findClickOnConditionBitmap(event),
        )

        is Swipe -> if (fromCounters != null || toCounters != null) DefaultDescription(icon = ContextCompat.getDrawable(context, getIconRes())) else SwipeDescription(
            from = from?.toPointF(),
            to = to?.toPointF(),
            path = path,
            swipeDurationMs = swipeDuration ?: 1,
        )

        is Pause -> PauseDescription(
            pauseDurationMs = pauseDuration ?: 1,
        )

        is SplitAction -> SplitDescription(
            subDescriptions = subActions.map { child ->
                when (val desc = child.toActionDescription(event)) {
                    is SwipeDescription -> desc.copy(startOffsetMs = (child as Swipe).waitBeforeMs ?: 0L)
                    is ClickDescription -> desc.copy(startOffsetMs = (child as Click).waitBeforeMs ?: 0L)
                    else -> desc
                }
            }
        )

        else -> DefaultDescription(
            icon = ContextCompat.getDrawable(context, getIconRes())
        )
    }

    fun hasMultipleSpatialPreviews(actions: List<Action>): Boolean =
        actions.count { it.toSpatialDescription() != null } >= 2

    /** Only fixed screen positions belong in the combined overlay. Condition-target clicks have no fixed point. */
    private fun Action.toSpatialDescription(): ItemBriefDescription? = when (this) {
        is Click -> position?.takeIf { positionType == Click.PositionType.USER_SELECTED && positionCounters == null }?.let {
            ClickDescription(position = it.toPointF(), pressDurationMs = pressDuration ?: 1L)
        }
        is Swipe -> if (fromCounters == null && toCounters == null && (from != null || to != null)) SwipeDescription(
            from = from?.toPointF(),
            to = to?.toPointF(),
            path = path,
            swipeDurationMs = swipeDuration ?: 1L,
        ) else null
        is SplitAction -> subActions.mapIndexedNotNull { index, child ->
            when (val description = child.toSpatialDescription()) {
                is ClickDescription -> description.copy(startOffsetMs = (child as Click).waitBeforeMs ?: 0L)
                is SwipeDescription -> description.copy(startOffsetMs = (child as Swipe).waitBeforeMs ?: 0L)
                else -> null
            }?.let { index to it }
        }.takeIf { it.isNotEmpty() }?.let { children ->
            SplitDescription(children.map { it.second }, children.map { it.first })
        }
        else -> null
    }

    private suspend fun Click.findClickOnConditionBitmap(event: Event): Bitmap? {
        if (positionType != Click.PositionType.ON_DETECTED_CONDITION) return null
        // OR clicks use whichever condition fulfills the event first, regardless of any saved ID.
        if (event !is ScreenEvent || event.conditionOperator == OR) return null

        return event.conditions
            .firstOrNull { it.id == clickOnConditionId }
            ?.let { condition ->
                when (condition) {
                    is ScreenCondition.Color -> context.createColorIndicatorDrawable(condition.color)?.toBitmap()
                    is ScreenCondition.Image -> bitmapRepository.getConditionPreviewBitmap(
                        condition = condition,
                        maxDimensionPx = DEFAULT_CONDITION_PREVIEW_MAX_PX,
                    )
                    is ScreenCondition.Number -> ContextCompat.getDrawable(context, UiR.drawable.ic_number_condition)?.toBitmap()
                    is ScreenCondition.Text -> ContextCompat.getDrawable(context, UiR.drawable.ic_text_condition)?.toBitmap()
                }
            }
    }
}
