/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.core.database.entity

import androidx.room.Embedded
import androidx.room.Relation

/** Read model for the scenarios list. Room reads these relationships in one transaction. */
data class ScenarioOverviewRow(
    @Embedded val scenario: ScenarioEntity,
    @Relation(entity = EventEntity::class, parentColumn = "id", entityColumn = "scenario_id")
    val events: List<EventOverviewRow>,
    @Relation(parentColumn = "id", entityColumn = "scenario_id")
    val stats: ScenarioStatsEntity?,
)

data class EventOverviewRow(
    @Embedded val event: EventEntity,
    @Relation(entity = ActionEntity::class, parentColumn = "id", entityColumn = "eventId", projection = ["id"])
    val actionIds: List<Long>,
    @Relation(parentColumn = "id", entityColumn = "eventId")
    val conditions: List<ConditionEntity>,
)
