/*
 * Copyright (C) 2025 Kevin Buzeau
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.Notification
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.PlaySound
import io.github.vibhor1102.macrion.core.domain.model.action.CaptureScreenshot
import io.github.vibhor1102.macrion.core.domain.model.action.SetText
import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.core.domain.model.action.SystemAction
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.feature.smart.debugging.R
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.filter.DebugReportTimelineFilter
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.filter.shouldFilter
import io.github.vibhor1102.macrion.feature.smart.debugging.utils.findWithId
import io.github.vibhor1102.macrion.feature.smart.debugging.utils.formatDebugTimelineTimestamp
import io.github.vibhor1102.macrion.core.domain.model.action.ExternalAction
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.getDurationsNs
import io.github.vibhor1102.macrion.feature.smart.debugging.utils.formatDebugTimelinePhaseDurationValue

import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import javax.inject.Inject


@OptIn(ExperimentalCoroutinesApi::class)
class DebugReportTimelineViewModel @Inject constructor(
    @ApplicationContext context: Context,
    debuggingRepository: DebuggingRepository,
    smartRepository: IRepository,
) : ViewModel() {

    /** List of filters applied to the timeline. */
    private val filters = MutableStateFlow<List<DebugReportTimelineFilter>>(emptyList())

    val uiState: StateFlow<DebugReportTimelineUiState> = debuggingRepository.getLastReportActivity()
        .flatMapLatest { recording ->
            if (recording == null) return@flatMapLatest flowOf(DebugReportTimelineUiState.NotAvailable)
            val scenarioId = recording.overview.scenarioId
            if (smartRepository.getScenario(scenarioId) == null) {
                return@flatMapLatest flowOf(DebugReportTimelineUiState.NotAvailable)
            }

            combine(
                smartRepository.getScreenEventsFlow(scenarioId),
                smartRepository.getTriggerEventsFlow(scenarioId),
                filters,
            ) { screenEvents, triggerEvents, userFilters ->
                recording.occurrences.toUiState(context, screenEvents, triggerEvents, userFilters)
            }
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = DebugReportTimelineUiState.Loading,
        )

    fun setFilters(timelineFilters: List<DebugReportTimelineFilter>) {
        filters.update { timelineFilters }
    }

    fun getFilters(): List<DebugReportTimelineFilter> = filters.value

    fun clearFilters() {
        filters.value = emptyList()
    }

    private fun List<DebugReportEventOccurrence>.toUiState(
        context: Context,
        screenEvents: List<ScreenEvent>,
        trigEvents: List<TriggerEvent>,
        filters: List<DebugReportTimelineFilter>,
    ): DebugReportTimelineUiState {
        val items = toUiStateItems(context, screenEvents, trigEvents, filters)

        val activeFilterCount = filters.getActiveCategoryCount(durationMs = lastOrNull()?.relativeTimestampMs ?: 0L)

        return when {
            isEmpty() -> DebugReportTimelineUiState.Empty
            items.isEmpty() -> DebugReportTimelineUiState.FilteredEmpty(
                durationMs = last().relativeTimestampMs,
                activeFilterCount = activeFilterCount,
            )
            else -> DebugReportTimelineUiState.Available(
                eventsOccurrences = items,
                durationMs = last().relativeTimestampMs,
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

    private fun List<DebugReportEventOccurrence>.toUiStateItems(
        context: Context,
        screenEvents: List<ScreenEvent>,
        trigEvents: List<TriggerEvent>,
        filters: List<DebugReportTimelineFilter>,
    ): List<DebugReportTimelineEventOccurrenceItem> =
        mapIndexedNotNull { index, occurrence ->
            if (filters.shouldFilter(occurrence))
                return@mapIndexedNotNull null

            val event = when (occurrence) {
                is DebugReportEventOccurrence.ScreenEvent -> screenEvents.findWithId(occurrence.eventId)
                is DebugReportEventOccurrence.TriggerEvent -> trigEvents.findWithId(occurrence.eventId)
            } ?: return@mapIndexedNotNull null
            val actions = event.actions.toUiStateItems()
            val durations = occurrence.getDurationsNs(getOrNull(index - 1)?.actionsCompletedAtNs)

            DebugReportTimelineEventOccurrenceItem(
                id = index,
                scenarioId = event.scenarioId.databaseId,
                eventName = event.name,
                legacyTimeText = if (durations == null)
                    occurrence.relativeTimestampMs.formatDebugTimelineTimestamp()
                else null,
                detectingDurationValue = durations?.detectingDurationNs?.formatDebugTimelinePhaseDurationValue(),
                actionsDurationValue = durations?.actionsDurationNs
                    ?.takeIf { actions.isNotEmpty() }
                    ?.formatDebugTimelinePhaseDurationValue(),
                occurrenceText = occurrence.getOccurrenceText(context),
                conditionsText = occurrence.conditionsResults.getConditionFulfilledText(context, event.conditions),
                actions = actions,
                occurrence = occurrence,
            )
        }

    private fun List<Action>.toUiStateItems(): List<DebugReportTimelineEventActionItem> =
        mapIndexed { index, action ->
            DebugReportTimelineEventActionItem(
                id = index,
                iconRes = action.getDebugIconRes(),
            )
        }

    private fun <T : DebugReportEventOccurrence> T.getOccurrenceText(context: Context) : String =
        when (this) {
            is DebugReportEventOccurrence.ScreenEvent ->
                context.getString(R.string.item_event_occurrence_frame_number, frameNumber)
            is DebugReportEventOccurrence.TriggerEvent ->
                context.getString(R.string.item_event_occurrence_trigger)
        }

    private fun <T : DebugReportConditionResult> List<T>.getConditionFulfilledText(
        context: Context,
        conditions: List<Condition>,
    ): String =
        when (size) {
            0 -> ""
            1 -> context.getString(
                R.string.item_event_occurrence_one_condition_fulfilled,
                conditions.findWithId(first().conditionId)?.name ?: "",
            )
            else -> context.resources.getQuantityString(
                R.plurals.item_event_occurrence_several_condition_processed,
                size,
                size,
            )
        }

    @DrawableRes
    private fun Action.getDebugIconRes(): Int =
        when (this) {
            is Click -> R.drawable.ic_click
            is Swipe -> R.drawable.ic_swipe
            is Pause -> R.drawable.ic_wait
            is Intent -> R.drawable.ic_intent
            is ToggleEvent ->  R.drawable.ic_toggle_event
            is ChangeCounter -> R.drawable.ic_change_counter
            is ExternalAction -> R.drawable.ic_external_action
            is Notification -> R.drawable.ic_action_notification
            is PlaySound -> R.drawable.ic_action_play_sound
            is CaptureScreenshot -> R.drawable.ic_action_screenshot
            is SetText -> R.drawable.ic_action_set_text
            is SystemAction -> R.drawable.ic_action_system
            is SplitAction -> io.github.vibhor1102.macrion.core.ui.R.drawable.ic_simultaneous_touch
        }
}
