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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details.condition

import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.DrawableRes
import androidx.lifecycle.ViewModel

import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.domain.ext.getConditionBitmap
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation.EQUALS
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation.GREATER
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation.GREATER_OR_EQUALS
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation.LOWER
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation.LOWER_OR_EQUALS
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.ui.utils.formatDuration
import io.github.vibhor1102.macrion.feature.smart.debugging.R
import io.github.vibhor1102.macrion.feature.smart.debugging.utils.formatDebugDuration

import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.core.base.extensions.toNaturalString
import javax.inject.Inject
import io.github.vibhor1102.macrion.core.ui.R as UiR


class DebugConditionContentViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val bitmapRepository: BitmapRepository,
) : ViewModel() {


    internal fun getItems(event: Event, occurrence: DebugReportEventOccurrence): List<EventOccurrenceItem> = buildList {
        add(event.toHeaderItem(context))
        when (event) {
            is ScreenEvent -> {
                val results = (occurrence as? DebugReportEventOccurrence.ScreenEvent)?.conditionsResults.orEmpty()
                addAll(results.toImageItems(context, event))
            }
            is TriggerEvent -> {
                val results = (occurrence as? DebugReportEventOccurrence.TriggerEvent)?.conditionsResults.orEmpty()
                addAll(results.toTriggerItems(context, event))
            }
        }
    }

    suspend fun loadConditionBitmap(condition: ScreenCondition.Image): Bitmap? =
        bitmapRepository.getConditionBitmap(condition)

    private fun Event.toHeaderItem(context: Context): EventOccurrenceItem.Header =
        EventOccurrenceItem.Header(
            conditionOperatorValueText = conditionOperator.getOperatorDisplayName(context),
        )

    private fun List<DebugReportConditionResult.ScreenCondition>.toImageItems(
        context: Context,
        event: ScreenEvent,
    ): List<EventOccurrenceItem> =
        event.conditions
            .sortedBy { condition -> condition.priority }
            .mapNotNull { condition ->
                this@toImageItems.find { result -> condition.id.databaseId == result.conditionId }?.let { result ->
                    EventOccurrenceItem.Screen(
                        id = result.conditionId,
                        condition = condition,
                        conditionName = condition.name,
                        durationText = result.detectionDurationMs.formatDebugDuration(),
                        shouldDetectedValue = condition.shouldBeDetected,
                        isFulfilledValue = result.isFulFilled,
                        confidenceValid = result.confidenceRate.toDisplayConfidence() >= condition.threshold.toMinimumConfidence(),
                        confidenceText = context.getString(
                            R.string.item_event_occurrence_details_image_confidence,
                            result.confidenceRate.toDisplayConfidence(), condition.threshold.toMinimumConfidence(),
                        ),
                    )
                }
            }

    private fun List<DebugReportConditionResult.TriggerCondition>.toTriggerItems(
        context: Context,
        event: TriggerEvent,
    ): List<EventOccurrenceItem> =
        event.conditions
            .mapNotNull { condition ->
                this@toTriggerItems.find { result -> condition.id.databaseId == result.conditionId }?.let { result ->
                    EventOccurrenceItem.Trigger(
                        id = result.conditionId,
                        conditionName = condition.name,
                        iconRes = condition.getIcon(),
                        description = condition.getDescription(context),
                        condition = condition,
                    )
                }
            }

    private fun TriggerCondition.getDescription(context: Context): String =
        when (this) {
            is TriggerCondition.OnBroadcastReceived -> context.getString(
                R.string.item_event_occurrence_details_trigger_desc_broadcast,
                intentAction.getIntentActionDisplayName(),
            )
            is TriggerCondition.OnCounterCountReached -> context.getString(
                R.string.item_event_occurrence_details_trigger_desc_counter,
                counterName,
                comparisonOperation.getComparisonOperationDisplayName(context),
                counterValue.toNaturalDisplayString(),
            )
            is TriggerCondition.OnTimerReached -> context.getString(
                R.string.item_event_occurrence_details_trigger_desc_timer,
                formatDuration(durationMs),
            )
        }

    @DrawableRes
    private fun TriggerCondition.getIcon(): Int =
        when (this) {
            is TriggerCondition.OnBroadcastReceived -> UiR.drawable.ic_broadcast_received
            is TriggerCondition.OnCounterCountReached -> UiR.drawable.ic_counter_reached
            is TriggerCondition.OnTimerReached -> UiR.drawable.ic_timer_reached
        }

    private fun Int.getOperatorDisplayName(context: Context) : String =
        when (this) {
            AND -> context.getString(UiR.string.condition_operator_and)
            OR -> context.getString(UiR.string.condition_operator_or)
            else -> ""
        }

    private fun String.getIntentActionDisplayName(): String {
        val lastDotIndex = lastIndexOf('.')

        return if (lastDotIndex != -1 && lastDotIndex != lastIndex) substring(lastDotIndex + 1)
        else this
    }

    private fun ComparisonOperation.getComparisonOperationDisplayName(context: Context): String =
        when (this) {
            GREATER -> context.getString(UiR.string.comparison_operator_greater)
            GREATER_OR_EQUALS -> context.getString(UiR.string.comparison_operator_greater_or_equals)
            EQUALS -> context.getString(UiR.string.comparison_operator_equals)
            LOWER_OR_EQUALS -> context.getString(UiR.string.comparison_operator_lower_or_equals)
            LOWER -> context.getString(UiR.string.comparison_operator_lower)
        }

    private fun Double.toDisplayConfidence(): Double =
        (this * 100).coerceIn(0.00, 100.00)

    private fun Int.toMinimumConfidence(): Double =
        100.00 - this

    private fun Double.toNaturalDisplayString(): String {
        return toNaturalString()
    }

    private fun CounterOperationValue.toNaturalDisplayString(): String =
        when (this) {
            is CounterOperationValue.Counter -> value
            is CounterOperationValue.ConditionPosition -> "?"
            is CounterOperationValue.Number -> value.toNaturalDisplayString()
        }
}
