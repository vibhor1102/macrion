package io.github.vibhor1102.macrion.core.database.entity

import androidx.room.ColumnInfo

/** Distinct `(eventId, external_action_name)` projection for external-action autocomplete queries. */
data class ExternalActionNameRow(
    @ColumnInfo(name = "eventId") val eventId: Long,
    @ColumnInfo(name = "external_action_name") val externalActionName: String,
)

/** Lightweight event projection for read-only views (e.g. debug reports). */
data class EventProjectionRow(
    @ColumnInfo(name = "id") val id: Long,
    @ColumnInfo(name = "type") val type: EventType,
    @ColumnInfo(name = "name") val name: String,
    @ColumnInfo(name = "priority") val priority: Int,
)

/** Lightweight condition label projection for debug timeline rows. */
data class ConditionLabelRow(
    @ColumnInfo(name = "id") val id: Long,
    @ColumnInfo(name = "eventId") val eventId: Long,
    @ColumnInfo(name = "name") val name: String,
)

/** Lightweight action type projection for debug timeline icon rows. */
data class ActionTypeRow(
    @ColumnInfo(name = "eventId") val eventId: Long,
    @ColumnInfo(name = "type") val type: ActionType,
)
