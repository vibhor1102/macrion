/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.filter

import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.event.EventLabel
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.filter.events.FilteredEventsSelectorItem
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.filter.events.FilteredEventsSelectorViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import kotlin.time.Duration

class FilteredEventsSelectorViewModelTest {

    private val debuggingRepository = mock<DebuggingRepository> {
        on { getLastReportOverview() }.thenReturn(flowOf(
            DebugReportOverview(
                scenarioId = 10,
                duration = Duration.ZERO,
                frameCount = 0,
                averageFrameProcessingDuration = Duration.ZERO,
                imageEventFulfilledCount = 0,
                triggerEventFulfilledCount = 0,
                counterNames = emptySet(),
            ),
        ))
    }
    private val smartRepository = mock<IRepository>()
    private val model = FilteredEventsSelectorViewModel(debuggingRepository, smartRepository)

    @Test
    fun repeatedInitializationKeepsCheckboxEditsAfterViewRecreation() = runTest {
        whenever(smartRepository.observeScreenEventLabels(10)).thenReturn(
            flowOf(listOf(EventLabel(20, "First screen event"), EventLabel(30, "Second screen event"))),
        )
        val original = DebugReportTimelineFilter.Events.Image(filteredIds = setOf(20))
        model.initializeFilter(original)
        model.setEventIncluded(20, included = true)
        model.setEventIncluded(30, included = false)

        model.initializeFilter(original)

        assertEquals(DebugReportTimelineFilter.Events.Image(filteredIds = setOf(30)), model.getFilter())
        assertEquals(
            listOf(
                FilteredEventsSelectorItem(20, "First screen event", eventState = true),
                FilteredEventsSelectorItem(30, "Second screen event", eventState = false),
            ),
            model.eventsItems.first(),
        )
        verify(smartRepository, never()).observeTriggerEventLabels(any())
    }

    @Test
    fun triggerPickerUsesTheReportScenarioAndPreservesFilterAll() = runTest {
        whenever(smartRepository.observeTriggerEventLabels(10)).thenReturn(flowOf(listOf(EventLabel(40, "Timer"))))
        model.initializeFilter(DebugReportTimelineFilter.Events.Trigger(filterAll = true))

        assertEquals(
            listOf(FilteredEventsSelectorItem(40, "Timer", eventState = true)),
            model.eventsItems.first(),
        )
        model.setEventIncluded(40, included = false)
        assertEquals(
            DebugReportTimelineFilter.Events.Trigger(filterAll = true, filteredIds = setOf(40)),
            model.getFilter(),
        )
        verify(smartRepository, never()).observeScreenEventLabels(any())
    }
}
