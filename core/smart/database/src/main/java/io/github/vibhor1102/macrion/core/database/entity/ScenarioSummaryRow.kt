/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.database.entity

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Relation

/** Scenario settings, event count, and usage without reading the event records. */
data class ScenarioSummaryRow(
    @Embedded val scenario: ScenarioEntity,
    @ColumnInfo(name = "event_count") val eventCount: Int,
    @Relation(parentColumn = "id", entityColumn = "scenario_id")
    val stats: ScenarioStatsEntity?,
)
