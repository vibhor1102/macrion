/*
 * Copyright (C) 2023 Kevin Buzeau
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
package io.github.vibhor1102.macrion.scenarios.list.model

internal data class ScenarioBackupSelection(
    val dumbSelection: Set<Long> = emptySet(),
    val smartSelection: Set<Long> = emptySet(),
) {
    fun isEmpty(): Boolean = dumbSelection.isEmpty() && smartSelection.isEmpty()

    fun restrictedTo(eligible: ScenarioBackupSelection): ScenarioBackupSelection =
        ScenarioBackupSelection(
            dumbSelection = dumbSelection intersect eligible.dumbSelection,
            smartSelection = smartSelection intersect eligible.smartSelection,
        )

    fun toggle(item: ScenarioListUiState.Item, eligible: ScenarioBackupSelection): ScenarioBackupSelection =
        when (item) {
            is ScenarioListUiState.Item.ScenarioItem.Valid.Dumb ->
                copy(dumbSelection = dumbSelection.toggleIfEligible(item.getScenarioId(), eligible.dumbSelection))
            is ScenarioListUiState.Item.ScenarioItem.Valid.Smart ->
                copy(smartSelection = smartSelection.toggleIfEligible(item.getScenarioId(), eligible.smartSelection))
            else -> this
        }

    companion object {
        fun eligibleItems(items: List<ScenarioListUiState.Item>): ScenarioBackupSelection {
            val dumbIds = mutableSetOf<Long>()
            val smartIds = mutableSetOf<Long>()
            items.forEach { item ->
                when (item) {
                    is ScenarioListUiState.Item.ScenarioItem.Valid.Dumb -> dumbIds += item.getScenarioId()
                    is ScenarioListUiState.Item.ScenarioItem.Valid.Smart -> smartIds += item.getScenarioId()
                    else -> Unit
                }
            }
            return ScenarioBackupSelection(dumbIds, smartIds)
        }
    }
}

private fun Set<Long>.toggleIfEligible(id: Long, eligibleIds: Set<Long>): Set<Long> = when {
    id !in eligibleIds -> this
    id in this -> this - id
    else -> this + id
}
