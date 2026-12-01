/*
 * Copyright (C) 2026 Kevin Buzeau
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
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
package io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.counter

import io.github.vibhor1102.macrion.core.common.actions.text.findCounterReferences
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Notification
import io.github.vibhor1102.macrion.core.domain.model.action.SetText
import io.github.vibhor1102.macrion.core.domain.model.action.renamePositionCounter
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue

internal fun Action.replaceCounterReference(oldName: String, newName: String): Action = when (this) {
    is ChangeCounter -> copy(
        counterName = counterName.replaceName(oldName, newName),
        operationValue = operationValue.replaceName(oldName, newName),
    )
    is Notification -> copy(messageText = messageText.replaceTemplateReference(oldName, newName))
    is SetText -> copy(text = text.replaceTemplateReference(oldName, newName))
    else -> renamePositionCounter(oldName, newName)
}

internal fun Condition.replaceCounterReference(oldName: String, newName: String): Condition = when (this) {
    is TriggerCondition.OnCounterCountReached -> copy(
        counterName = counterName.replaceName(oldName, newName),
        counterValue = counterValue.replaceName(oldName, newName),
    )
    is ScreenCondition.Number -> copy(counterValue = counterValue.replaceName(oldName, newName))
    else -> this
}

private fun CounterOperationValue.replaceName(oldName: String, newName: String): CounterOperationValue =
    if (this is CounterOperationValue.Counter && value == oldName) CounterOperationValue.Counter(newName) else this

private fun String.replaceName(oldName: String, newName: String): String = if (this == oldName) newName else this

private fun String.replaceTemplateReference(oldName: String, newName: String): String =
    if (oldName in findCounterReferences()) replace("{$oldName}", "{$newName}") else this
