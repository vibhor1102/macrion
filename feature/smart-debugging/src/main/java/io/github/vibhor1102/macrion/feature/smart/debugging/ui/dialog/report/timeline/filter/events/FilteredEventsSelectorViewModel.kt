/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.filter.events

import androidx.lifecycle.ViewModel
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.event.EventLabel
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.observeReportContents
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.filter.DebugReportTimelineFilter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import javax.inject.Inject

class FilteredEventsSelectorViewModel @Inject constructor(
    debuggingRepository: DebuggingRepository,
    smartRepository: IRepository,
) : ViewModel() {

    private val filter = MutableStateFlow<DebugReportTimelineFilter.Events?>(null)

    private val eventLabels = debuggingRepository.getLastReportOverview()
        .observeReportContents(emptyList<EventLabel>()) { overview ->
            flow {
                val labels = when (filter.filterNotNull().first()) {
                    is DebugReportTimelineFilter.Events.Image -> smartRepository.observeScreenEventLabels(overview.scenarioId)
                    is DebugReportTimelineFilter.Events.Trigger -> smartRepository.observeTriggerEventLabels(overview.scenarioId)
                }
                emitAll(labels)
            }
        }

    val eventsItems: Flow<List<FilteredEventsSelectorItem>> = combine(eventLabels, filter) { labels, draft ->
        labels.map { label ->
            FilteredEventsSelectorItem(
                eventId = label.id,
                eventName = label.name,
                eventState = label.id !in draft?.filteredIds.orEmpty(),
            )
        }
    }

    fun initializeFilter(initial: DebugReportTimelineFilter.Events) {
        filter.compareAndSet(null, initial)
    }

    fun setEventIncluded(eventId: Long, included: Boolean) {
        filter.update { draft ->
            draft?.copyFilter(
                filteredIds = if (included) draft.filteredIds - eventId else draft.filteredIds + eventId,
            )
        }
    }

    fun getFilter(): DebugReportTimelineFilter.Events =
        checkNotNull(filter.value) { "The filter must be initialized before it can be saved" }
}
