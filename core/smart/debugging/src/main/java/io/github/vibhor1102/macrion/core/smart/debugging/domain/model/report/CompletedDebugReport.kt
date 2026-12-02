/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report

/** Activity and counter state recorded during the session identified by [overview]. */
data class DebugReportActivity(
    val overview: DebugReportOverview,
    val occurrences: List<DebugReportEventOccurrence>,
    val initialCounters: List<DebugReportCounterInitialValue>,
)

/**
 * A Timeline row's position in the original recording, before hiding any rows with filters.
 * Its recorded value helps detect when another report has replaced the original.
 */
data class DebugReportOccurrenceSelection(
    val scenarioId: Long,
    val index: Int,
    val occurrence: DebugReportEventOccurrence,
)

internal fun DebugReportActivity.contains(selection: DebugReportOccurrenceSelection): Boolean =
    overview.scenarioId == selection.scenarioId && occurrences.getOrNull(selection.index) == selection.occurrence

/** Aggregate timings for the same recording as [overview]. */
data class DebugReportConditionTimings(
    val overview: DebugReportOverview,
    val profiles: List<ConditionProfile>,
)
