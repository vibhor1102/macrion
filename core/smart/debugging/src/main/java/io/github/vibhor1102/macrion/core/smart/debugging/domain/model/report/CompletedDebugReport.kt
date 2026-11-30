/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report

/** Activity and counter state recorded during the session identified by [overview]. */
data class DebugReportActivity(
    val overview: DebugReportOverview,
    val occurrences: List<DebugReportEventOccurrence>,
    val initialCounters: List<DebugReportCounterInitialValue>,
)

/** Aggregate timings for the same recording as [overview]. */
data class DebugReportConditionTimings(
    val overview: DebugReportOverview,
    val profiles: List<ConditionProfile>,
)
