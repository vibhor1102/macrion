package io.github.vibhor1102.macrion.core.database.entity

import androidx.room.ColumnInfo

/**
 * Lightweight SQL-aggregated projection row for the home scenarios list.
 * Replaces hydrating every ConditionEntity and every action ID row just to compute counts
 * and locate the single lowest-priority screen condition per IMAGE_EVENT.
 */
data class ScenarioOverviewEventProjection(
    @ColumnInfo(name = "scenario_id") val scenarioId: Long,
    @ColumnInfo(name = "event_id") val eventId: Long,
    @ColumnInfo(name = "event_name") val eventName: String,
    @ColumnInfo(name = "event_type") val eventType: EventType,
    @ColumnInfo(name = "event_priority") val eventPriority: Int,
    @ColumnInfo(name = "action_count") val actionCount: Int,
    @ColumnInfo(name = "screen_condition_count") val screenConditionCount: Int,
    @ColumnInfo(name = "first_screen_condition_id") val firstScreenConditionId: Long?,
)
