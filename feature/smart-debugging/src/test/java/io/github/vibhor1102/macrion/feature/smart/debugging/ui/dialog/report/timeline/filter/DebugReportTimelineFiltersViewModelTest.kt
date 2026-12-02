/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.filter

import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugReportTimelineFiltersViewModelTest {
    @Test
    fun aZeroDurationReportOnlyAllowsTheFirstInstant() {
        val model = DebugReportTimelineFiltersViewModel()
        model.setupUserValues(0, listOf(DebugReportTimelineFilter.Time(10, 20)))

        model.setUserTimeRange(10, 20)

        assertEquals(DebugReportTimelineFilter.Time(0, 0), model.getAllFilters().first())
    }

    @Test
    fun rangeUpdatesApplyBothHandlesTogetherAndClampTheEnd() {
        val model = DebugReportTimelineFiltersViewModel()
        model.setupUserValues(100, listOf(DebugReportTimelineFilter.Time(0, 10)))

        model.setUserTimeRange(40, 90)
        assertEquals(DebugReportTimelineFilter.Time(40, 90), model.getAllFilters().first())

        model.setUserTimeRange(100, 100)
        assertEquals(DebugReportTimelineFilter.Time(99, 100), model.getAllFilters().first())
    }

    @Test
    fun recreatingTheDialogKeepsTheUnsavedFilters() {
        val model = DebugReportTimelineFiltersViewModel()
        model.setupUserValues(100, emptyList())
        model.setUserTimeRange(30, 60)
        model.toggleShowImageEvents()
        model.setEventsFilter(DebugReportTimelineFilter.Events.Trigger(filteredIds = setOf(42)))

        model.setupUserValues(100, emptyList())

        assertEquals(DebugReportTimelineFilter.Time(30, 60), model.getAllFilters().first())
        assertTrue(model.getImageEventsFilter().filterAll)
        assertEquals(setOf(42L), model.getTriggerEventsFilter().filteredIds)
    }

    @Test
    fun selectingAnEventOnlyFiltersOccurrencesOfItsCategory() {
        val occurrence = DebugReportEventOccurrence.TriggerEvent(
            eventId = 42, relativeTimestampMs = 0,
            conditionsResults = emptyList(), counterChanges = emptyList(), eventStateChanges = emptyList(),
        )

        assertFalse(DebugReportTimelineFilter.Events.Image(filteredIds = setOf(42)).shouldFilter(occurrence))
        assertTrue(DebugReportTimelineFilter.Events.Trigger(filteredIds = setOf(42)).shouldFilter(occurrence))
    }
}
