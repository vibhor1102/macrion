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
package io.github.vibhor1102.macrion.feature.smart.debugging.di

import io.github.vibhor1102.macrion.core.common.overlays.di.OverlayComponent
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.conditiontry.TryImageConditionViewModel
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.eventtry.TryElementViewModel
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.DebugReportViewModel
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.overview.DebugReportOverviewViewModel
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.DebugReportTimelineViewModel
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details.DebugReportEventOccurrenceDetailsViewModel
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details.condition.DebugConditionContentViewModel
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details.counter.DebugCounterStateContentViewModel
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details.event.DebugEventsStateContentViewModel
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.filter.DebugReportTimelineFiltersViewModel
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.filter.events.FilteredEventsSelectorViewModel
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.activity.EventActivityViewModel
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.conditions.ConditionPerformanceViewModel

import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn

@EntryPoint
@InstallIn(OverlayComponent::class)
interface DebuggingViewModelsEntryPoint {
    fun eventActivityViewModel(): EventActivityViewModel
    fun conditionPerformanceViewModel(): ConditionPerformanceViewModel
    fun debugConditionContentViewModel(): DebugConditionContentViewModel
    fun debugCounterStateContentViewModel(): DebugCounterStateContentViewModel
    fun debugEventStateContentViewModel(): DebugEventsStateContentViewModel
    fun debugReportViewModel(): DebugReportViewModel
    fun debugReportEventOccurrenceViewModel(): DebugReportEventOccurrenceDetailsViewModel
    fun debugReportOverviewViewModel(): DebugReportOverviewViewModel
    fun debugReportTimelineViewModel(): DebugReportTimelineViewModel
    fun debugReportTimelineFiltersViewModel(): DebugReportTimelineFiltersViewModel
    fun filteredEventsSelectorViewModel(): FilteredEventsSelectorViewModel
    fun tryElementViewModel(): TryElementViewModel
    fun tryImageConditionViewModel(): TryImageConditionViewModel
}
