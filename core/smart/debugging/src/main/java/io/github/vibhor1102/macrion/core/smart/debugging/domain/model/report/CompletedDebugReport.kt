/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report

/** Activity and counter state recorded during the session identified by [overview]. */
data class DebugReportActivity(
    val overview: DebugReportOverview,
    val occurrences: List<DebugReportEventOccurrence>,
    val initialCounters: List<DebugReportCounterInitialValue>,
    val revision: Long = 0,
)

/**
 * A Timeline row's position in one published recording, before hiding any rows with filters.
 */
data class DebugReportOccurrenceSelection(
    val scenarioId: Long,
    val index: Int,
    val occurrence: DebugReportEventOccurrence,
    val reportRevision: Long = 0,
)

internal fun DebugReportActivity.contains(selection: DebugReportOccurrenceSelection): Boolean =
    revision == selection.reportRevision && overview.scenarioId == selection.scenarioId &&
        occurrences.getOrNull(selection.index) == selection.occurrence

/** Aggregate timings for the same recording as [overview]. */
data class DebugReportConditionTimings(
    val overview: DebugReportOverview,
    val profiles: List<ConditionProfile>,
)
