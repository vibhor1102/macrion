/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.actions.text.findCounterReferences
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Notification
import io.github.vibhor1102.macrion.core.domain.model.action.SetText
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.hasDetectableCondition
import io.github.vibhor1102.macrion.core.domain.model.action.positionCounterNames
import io.github.vibhor1102.macrion.core.domain.model.action.referencedPositionConditions
import io.github.vibhor1102.macrion.core.domain.model.action.requiredPositionConditions
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.IEditionState

internal sealed interface UnresolvedActionReference {
    data class Counter(val name: String) : UnresolvedActionReference
    data class Position(val conditionId: Identifier) : UnresolvedActionReference
    data class ToggleTarget(val eventId: Identifier?) : UnresolvedActionReference
}

/** Resolve references against the destination draft and the copies that will be inserted with it. */
internal class CopyReferenceCheck(editionState: IEditionState, eventsToCopy: List<Event>) {
    private val events = (editionState.getAllEditedEvents() + eventsToCopy).associateBy { it.id }
    private val hasCounter: (String) -> Boolean = { editionState.getCounter(it) != null }

    fun unresolved(action: Action): Sequence<UnresolvedActionReference> {
        if (action is SplitAction) return action.subActions.asSequence().flatMap(::unresolved)

        return sequence {
            val counterNames = when (action) {
                is ChangeCounter -> listOfNotNull(action.counterName, action.operationValue.counterName())
                is Notification -> action.messageText.findCounterReferences()
                is SetText -> action.text.findCounterReferences()
                else -> emptyList()
            }
            if (action is ToggleEvent && !action.toggleAll) {
                // The picker edits the whole toggle list, so report only the first missing target.
                val missing = action.eventToggles.firstOrNull { it.targetEventId !in events }
                if (missing != null) yield(UnresolvedActionReference.ToggleTarget(missing.targetEventId))
            }
            (counterNames + action.positionCounterNames()).distinct().forEach { name ->
                if (!hasCounter(name)) yield(UnresolvedActionReference.Counter(name))
            }
            action.referencedPositionConditions().distinct().forEach { conditionId ->
                val event = events[action.eventId] as? ScreenEvent
                if (!action.canUsePositionReference(event, conditionId)) {
                    yield(UnresolvedActionReference.Position(conditionId))
                }
            }
        }
    }
}

private fun Action.canUsePositionReference(event: ScreenEvent?, conditionId: Identifier): Boolean {
    if (event == null) return false
    // OR clicks use the first matched condition. A stored ID must still belong to their event.
    return if (conditionId in requiredPositionConditions(event.conditionOperator)) {
        event.hasDetectableCondition(conditionId)
    } else {
        event.conditions.any { it.id == conditionId }
    }
}

internal fun Condition.missingCounterNames(editionState: IEditionState): Sequence<String> {
    val names = when (this) {
        is TriggerCondition.OnCounterCountReached -> listOfNotNull(counterName, counterValue.counterName())
        is ScreenCondition.Number -> listOfNotNull(counterValue.counterName())
        else -> emptyList()
    }
    return names.asSequence().distinct().filter { editionState.getCounter(it) == null }
}

private fun CounterOperationValue.counterName(): String? = (this as? CounterOperationValue.Counter)?.value
