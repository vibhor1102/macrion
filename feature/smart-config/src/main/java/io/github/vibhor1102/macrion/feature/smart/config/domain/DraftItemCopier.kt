/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.domain

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.identifier.IdentifierCreator
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.Event

/** Assigns fresh draft IDs and repairs references between items in the same copy. */
internal class DraftItemCopier(
    private val eventIds: IdentifierCreator,
    private val conditionIds: IdentifierCreator,
    private val actionIds: IdentifierCreator,
    private val intentExtraIds: IdentifierCreator,
    private val eventToggleIds: IdentifierCreator,
) {
    fun copyEvents(sources: List<Event>, scenarioId: Identifier): List<Event> {
        val copiedEventIds = sources.associate { event -> event.id to eventIds.generateNewIdentifier() }
        return sources.map { source -> copyEvent(source, scenarioId, copiedEventIds) }
    }

    private fun copyEvent(
        source: Event,
        scenarioId: Identifier,
        copiedEventIds: Map<Identifier, Identifier>,
    ): Event {
        val eventId = copiedEventIds.getValue(source.id)
        val copiedConditionIds = mutableMapOf<Identifier, Identifier>()
        val conditions = source.conditions.map { condition ->
            copyCondition(condition, eventId).also { copiedConditionIds[condition.id] = it.id }
        }
        return source.copyBase(
            id = eventId,
            scenarioId = scenarioId,
            conditions = conditions,
            actions = source.actions.map { copyAction(it, eventId, copiedConditionIds, copiedEventIds) },
        )
    }

    fun copyCondition(source: Condition, eventId: Identifier): Condition =
        source.copyForEvent(eventId = eventId, id = conditionIds.generateNewIdentifier())

    fun copyAction(source: Action, eventId: Identifier): Action =
        copyAction(source, eventId, emptyMap(), emptyMap())

    private fun copyAction(
        source: Action,
        eventId: Identifier,
        copiedConditionIds: Map<Identifier, Identifier>,
        copiedEventIds: Map<Identifier, Identifier>,
    ): Action {
        val actionId = actionIds.generateNewIdentifier()
        fun remapCondition(id: Identifier?): Identifier? = id?.let { copiedConditionIds[it] ?: it }

        return when (source) {
            is Click -> source.copy(
                id = actionId,
                eventId = eventId,
                clickOnConditionId = if (source.positionType == Click.PositionType.ON_DETECTED_CONDITION) {
                    remapCondition(source.clickOnConditionId)
                } else null,
            )
            is ChangeCounter -> source.copy(
                id = actionId,
                eventId = eventId,
                operationValue = (source.operationValue as? CounterOperationValue.ConditionPosition)?.let {
                    it.copy(conditionId = remapCondition(it.conditionId))
                } ?: source.operationValue,
            )
            is SplitAction -> source.copy(
                id = actionId,
                eventId = eventId,
                subActions = source.subActions.map { copyAction(it, eventId, copiedConditionIds, copiedEventIds) },
            )
            is Intent -> source.copy(
                id = actionId,
                eventId = eventId,
                extras = source.extras?.map { extra ->
                    extra.copy(id = intentExtraIds.generateNewIdentifier(), actionId = actionId)
                },
            )
            is ToggleEvent -> source.copy(
                id = actionId,
                eventId = eventId,
                eventToggles = source.eventToggles.map { toggle ->
                    toggle.copy(
                        id = eventToggleIds.generateNewIdentifier(),
                        actionId = actionId,
                        targetEventId = copiedEventIds[toggle.targetEventId] ?: toggle.targetEventId,
                    )
                },
            )
            else -> source.copyBase(id = actionId, eventId = eventId)
        }
    }
}
