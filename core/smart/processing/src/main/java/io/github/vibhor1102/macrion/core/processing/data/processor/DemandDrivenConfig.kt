/*
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.processing.data.processor

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.CaptureScreenshot
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.SetText
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.core.domain.model.action.SystemAction
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent

/**
 * Execution mode for the unified demand-driven detection architecture.
 *
 * - [BASELINE]: Existing behavior with all experimental optimizations disabled.
 * - [EXACT]: Demand-driven scheduler + safe frame borrowing + single observation cache +
 *   consumer-aware `DECISION_ONLY` vs `FULL_RESULT` contracts + selective ROI tracking +
 *   OHPC `ExactParity` (preserves exact OpenCV decisions even on low-contrast windows).
 * - [FAST]: Same architecture with OHPC `FastRuntime` (skips per-window ill-conditioned
 *   fallback; faster on host benchmarks but carries low-contrast divergence risk).
 */
enum class DemandDrivenMode(val ohpcModeCode: Int) {
    BASELINE(ohpcModeCode = 0),
    EXACT(ohpcModeCode = 1),
    FAST(ohpcModeCode = 2),
}

/**
 * Consumer-aware result contract for a single condition evaluation.
 *
 * - [DECISION_ONLY]: Only the boolean `isDetected` outcome is observable by downstream actions
 *   and listeners. Native matchers may skip `exact_miss_metadata` and non-observable `near_tie`
 *   fallbacks while preserving exact detection decisions.
 * - [FULL_RESULT]: Full position, size, confidence, or parsed number metadata may be observed.
 *   Native matchers must preserve full OpenCV tie-breaking and metadata.
 */
enum class ResultContract {
    DECISION_ONLY,
    FULL_RESULT,
}

/** Immutable compiled consumer-aware contract map for a scenario session. */
internal class DemandDrivenContracts(
    private val conditionContracts: Map<Identifier, ResultContract>,
    val decisionOnlyCount: Int,
    val fullResultCount: Int,
) {
    fun contractFor(conditionId: Identifier): ResultContract =
        conditionContracts[conditionId] ?: ResultContract.FULL_RESULT

    fun isDecisionOnly(conditionId: Identifier): Boolean =
        contractFor(conditionId) == ResultContract.DECISION_ONLY
}

/**
 * Conservatively compiles [ResultContract] per condition from the existing domain objects.
 *
 * Any uncertainty (attached debug/progress listener, OCR/number output, condition-based click,
 * condition-position counter operand, or unknown action subtype referencing a condition) promotes
 * the condition to [ResultContract.FULL_RESULT].
 */
internal object DemandDrivenContractCompiler {

    fun compile(
        screenEvents: List<ScreenEvent>,
        triggerEvents: List<TriggerEvent>,
        hasObservableListener: Boolean,
    ): DemandDrivenContracts {
        val map = mutableMapOf<Identifier, ResultContract>()
        var decisionOnly = 0
        var fullResult = 0

        val allEvents: List<Event> = screenEvents + triggerEvents
        for (event in allEvents) {
            val fullResultConditionIds = collectFullResultConditionIds(event, hasObservableListener)
            for (condition in event.conditions) {
                val contract = when {
                    hasObservableListener -> ResultContract.FULL_RESULT
                    condition is ScreenCondition.Number -> ResultContract.FULL_RESULT
                    condition.id in fullResultConditionIds -> ResultContract.FULL_RESULT
                    condition is ScreenCondition.Image || condition is ScreenCondition.Color -> ResultContract.DECISION_ONLY
                    else -> ResultContract.FULL_RESULT
                }
                map[condition.id] = contract
                if (contract == ResultContract.DECISION_ONLY) decisionOnly++ else fullResult++
            }
        }
        return DemandDrivenContracts(map, decisionOnly, fullResult)
    }

    private fun collectFullResultConditionIds(
        event: Event,
        hasObservableListener: Boolean,
    ): Set<Identifier> {
        if (hasObservableListener) return event.conditions.mapTo(mutableSetOf(), Condition::id)
        val required = mutableSetOf<Identifier>()
        for (action in event.actions) {
            collectFullResultConditionIdsFromAction(action, event, required)
        }
        return required
    }

    private fun collectFullResultConditionIdsFromAction(
        action: Action,
        event: Event,
        required: MutableSet<Identifier>,
    ) {
        when (action) {
            is Click -> {
                val condId = action.clickOnConditionId
                if (action.positionType == Click.PositionType.ON_DETECTED_CONDITION && condId != null) {
                    required.add(condId)
                }
            }
            is ChangeCounter -> {
                val opValue = action.operationValue
                if (opValue is CounterOperationValue.ConditionPosition) {
                    opValue.conditionId?.let(required::add)
                }
            }
            is SplitAction -> {
                for (subAction in action.subActions) {
                    collectFullResultConditionIdsFromAction(subAction, event, required)
                }
            }
            is Swipe,
            is Pause,
            is Intent,
            is ToggleEvent,
            is SystemAction,
            is SetText,
            is CaptureScreenshot,
            -> Unit
            else -> {
                // Conservatively promote all event conditions to FULL_RESULT for unknown action types.
                for (cond in event.conditions) required.add(cond.id)
            }
        }
    }
}
