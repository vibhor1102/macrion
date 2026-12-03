/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.dumb.data.database

import androidx.room.Embedded
import androidx.room.Relation

/** Scenario metadata and top-level action counts without the gesture payload. */
data class DumbScenarioOverviewRow(
    @Embedded val scenario: DumbScenarioEntity,
    @Relation(parentColumn = "id", entityColumn = "dumb_scenario_id")
    val usage: List<DumbScenarioStatsEntity>,
    val actionCount: Int,
    val clickCount: Int,
    val swipeCount: Int,
    val pauseCount: Int,
)
