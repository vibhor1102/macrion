/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline

import android.content.Context
import androidx.annotation.DrawableRes
import io.github.vibhor1102.macrion.core.domain.model.scenario.ActionKind
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioTimelineMetadata
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportActivity
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOccurrenceSelection
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.getDurationsNs
import io.github.vibhor1102.macrion.feature.smart.debugging.R
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.filter.DebugReportTimelineFilter
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.filter.shouldFilter
import io.github.vibhor1102.macrion.feature.smart.debugging.utils.formatDebugTimelinePhaseDurationValue
import io.github.vibhor1102.macrion.feature.smart.debugging.utils.formatDebugTimelineTimestamp
import io.github.vibhor1102.macrion.core.ui.R as UiR

internal fun DebugReportActivity.toTimelineUiState(
    context: Context,
    metadata: ScenarioTimelineMetadata,
    filters: List<DebugReportTimelineFilter>,
): DebugReportTimelineUiState {
    if (occurrences.isEmpty()) return DebugReportTimelineUiState.Empty

    val durationMs = occurrences.last().relativeTimestampMs
    val activeFilterCount = filters.getActiveCategoryCount(durationMs)
    val screenEventNamesById = metadata.screenEvents.associateBy({ it.id }, { it.name })
    val triggerEventNamesById = metadata.triggerEvents.associateBy({ it.id }, { it.name })
    val actionItemsByEventId = HashMap<Long, List<DebugReportTimelineEventActionItem>>()

    val items = occurrences.mapIndexedNotNull { index, occurrence ->
        if (filters.shouldFilter(occurrence))
            return@mapIndexedNotNull null

        val eventName = when (occurrence) {
            is DebugReportEventOccurrence.ScreenEvent -> screenEventNamesById[occurrence.eventId]
            is DebugReportEventOccurrence.TriggerEvent -> triggerEventNamesById[occurrence.eventId]
        } ?: return@mapIndexedNotNull null

        val configuredActions = actionItemsByEventId.getOrPut(occurrence.eventId) {
            metadata.actionKindsByEventId[occurrence.eventId]
                .orEmpty()
                .mapIndexed { actionIndex, kind ->
                    DebugReportTimelineEventActionItem(
                        id = actionIndex,
                        iconRes = kind.getDebugIconRes(),
                    )
                }
        }
        val completedCount = occurrence.completedActionCountBeforeInterruption
        val failures = occurrence.failedActionIndices.toSet()
        val actions = if (failures.isEmpty()) {
            completedCount?.let(configuredActions::take) ?: configuredActions
        } else {
            configuredActions.filterIndexed { actionIndex, _ ->
                actionIndex !in failures &&
                    (completedCount == null || actionIndex.toLong() < completedCount.toLong() + failures.size)
            }
        }
        val durations = occurrence.getDurationsNs(occurrences.getOrNull(index - 1)?.actionsCompletedAtNs)

        DebugReportTimelineEventOccurrenceItem(
            selection = DebugReportOccurrenceSelection(
                scenarioId = overview.scenarioId,
                index = index,
                occurrence = occurrence,
                reportRevision = revision,
            ),
            eventName = eventName,
            legacyTimeText = if (durations == null)
                occurrence.relativeTimestampMs.formatDebugTimelineTimestamp()
            else null,
            detectingDurationValue = durations?.detectingDurationNs?.formatDebugTimelinePhaseDurationValue(),
            actionsDurationValue = durations?.actionsDurationNs
                ?.takeIf { configuredActions.isNotEmpty() }
                ?.formatDebugTimelinePhaseDurationValue(),
            occurrenceText = when {
                completedCount != null -> context.getString(R.string.item_event_occurrence_interrupted, completedCount)
                failures.isNotEmpty() -> context.getString(R.string.item_event_occurrence_failed_actions, failures.size)
                else -> occurrence.getOccurrenceText(context)
            },
            conditionsText = occurrence.conditionsResults.getConditionFulfilledText(context, metadata.conditionNamesById),
            actions = actions,
        )
    }

    return if (items.isEmpty()) {
        DebugReportTimelineUiState.FilteredEmpty(
            durationMs = durationMs,
            activeFilterCount = activeFilterCount,
        )
    } else {
        DebugReportTimelineUiState.Available(
            eventsOccurrences = items,
            durationMs = durationMs,
            activeFilterCount = activeFilterCount,
        )
    }
}

private fun List<DebugReportTimelineFilter>.getActiveCategoryCount(durationMs: Long): Int =
    count { filter ->
        when (filter) {
            is DebugReportTimelineFilter.Time ->
                filter.lowerBoundMs > 0L || filter.upperBoundMs < durationMs
            is DebugReportTimelineFilter.Events ->
                filter.filterAll || filter.filteredIds.isNotEmpty()
        }
    }

private fun DebugReportEventOccurrence.getOccurrenceText(context: Context): String =
    when (this) {
        is DebugReportEventOccurrence.ScreenEvent ->
            context.getString(R.string.item_event_occurrence_frame_number, frameNumber)
        is DebugReportEventOccurrence.TriggerEvent ->
            context.getString(R.string.item_event_occurrence_trigger)
    }

private fun List<DebugReportConditionResult>.getConditionFulfilledText(
    context: Context,
    conditionNamesById: Map<Long, String>,
): String =
    when (size) {
        0 -> ""
        1 -> context.getString(
            R.string.item_event_occurrence_one_condition_fulfilled,
            conditionNamesById[first().conditionId] ?: "",
        )
        else -> context.resources.getQuantityString(
            R.plurals.item_event_occurrence_several_condition_processed,
            size,
            size,
        )
    }

@DrawableRes
private fun ActionKind.getDebugIconRes(): Int =
    when (this) {
        ActionKind.CLICK -> UiR.drawable.ic_click
        ActionKind.SWIPE -> UiR.drawable.ic_swipe
        ActionKind.PAUSE -> UiR.drawable.ic_wait
        ActionKind.INTENT -> UiR.drawable.ic_intent
        ActionKind.TOGGLE_EVENT -> UiR.drawable.ic_toggle_event
        ActionKind.CHANGE_COUNTER -> UiR.drawable.ic_change_counter
        ActionKind.EXTERNAL_ACTION -> UiR.drawable.ic_external_action
        ActionKind.NOTIFICATION -> UiR.drawable.ic_action_notification
        ActionKind.PLAY_SOUND -> UiR.drawable.ic_action_play_sound
        ActionKind.CAPTURE_SCREENSHOT -> UiR.drawable.ic_action_screenshot
        ActionKind.TEXT -> UiR.drawable.ic_action_set_text
        ActionKind.SYSTEM -> UiR.drawable.ic_action_system
        ActionKind.SPLIT_ACTION -> io.github.vibhor1102.macrion.core.ui.R.drawable.ic_simultaneous_touch
    }
