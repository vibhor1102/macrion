/*
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.backup.data

import io.github.vibhor1102.macrion.core.dumb.data.database.DumbActionEntity
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbActionType
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioWithActions

internal fun projectSimpleScenario(scenario: DumbScenarioWithActions): KlickrCompatibilityProjection<DumbScenarioWithActions> {
    val detached = scenario.detachedCopy()
    val losses = mutableListOf<KlickrCompatibilityLoss>()
    val curvedSwipeCount = detached.dumbActions.count { action ->
        action.type == DumbActionType.SWIPE &&
            action.swipePath?.isCurved == true
    }
    if (curvedSwipeCount > 0) losses += KlickrCompatibilityLoss(
        reason = KlickrCompatibilityLossReason.CURVED_SWIPE,
        componentCount = curvedSwipeCount,
        scenarioId = detached.scenario.id,
    )
    val compatibleActions = detached.dumbActions.filterNot {
        it.type == DumbActionType.SPLIT_ACTION ||
            (it.type == DumbActionType.SWIPE && it.swipePath?.isCurved == true)
    }.map { it.copy(swipePath = null) }
    val removed = detached.dumbActions.size - compatibleActions.size - curvedSwipeCount
    if (removed > 0) {
        losses += KlickrCompatibilityLoss(
            reason = KlickrCompatibilityLossReason.UNSUPPORTED_COMPONENT,
            componentCount = removed,
            scenarioId = detached.scenario.id,
        )
    }
    if (compatibleActions.isEmpty()) {
        losses += KlickrCompatibilityLoss(
            reason = KlickrCompatibilityLossReason.MEANINGLESS_SCENARIO,
            componentCount = 1,
            scenarioId = detached.scenario.id,
        )
        return KlickrCompatibilityProjection(value = null, losses = losses)
    }
    val pauseIds = ExportPauseIds(detached.dumbActions.map { it.id })
    val timedActions = compatibleActions.flatMap { action ->
        if (action.type != DumbActionType.CLICK && action.type != DumbActionType.SWIPE) listOf(action)
        else buildList {
            fun pause(duration: Long) = DumbActionEntity(
                id = pauseIds.next(), dumbScenarioId = action.dumbScenarioId,
                name = "Pause", type = DumbActionType.PAUSE, pauseDuration = duration,
            )
            action.waitBeforeMs?.takeIf { it > 0 }?.let { add(pause(it)) }
            add(action.copy(waitBeforeMs = null, waitAfterMs = null))
            action.waitAfterMs?.takeIf { it > 0 }?.let { add(pause(it)) }
        }
    }.mapIndexed { index, action -> action.copy(priority = index) }
    return KlickrCompatibilityProjection(
        value = detached.copy(dumbActions = timedActions, dumbActionsWithSubActions = emptyList()),
        losses = losses,
    )
}

private fun DumbScenarioWithActions.detachedCopy(): DumbScenarioWithActions = copy(
    scenario = scenario.copy(),
    dumbActions = dumbActions.map { it.copy() },
    stats = stats?.copy(),
    dumbActionsWithSubActions = dumbActionsWithSubActions.map { action ->
        action.copy(action = action.action.copy(), splitItems = action.splitItems.map { it.copy() })
    },
)
