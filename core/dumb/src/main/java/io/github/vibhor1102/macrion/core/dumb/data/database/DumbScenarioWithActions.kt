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
package io.github.vibhor1102.macrion.core.dumb.data.database

import kotlinx.serialization.Serializable

/** Serializable Simple scenario snapshot. The ZIP format stores stroke groups separately from the base actions. */
@Serializable
data class DumbScenarioWithActions(
    val scenario: DumbScenarioEntity,
    val dumbActions: List<DumbActionEntity>,
    val stats: DumbScenarioStatsEntity?,
    val dumbActionsWithSubActions: List<DumbActionWithSubActions> = emptyList(),
)

/** Reattach archived stroke groups to their base actions before handing them to the Room writer. */
internal fun DumbScenarioWithActions.toScenarioRecord(): DumbScenarioRecord {
    val groupsByActionId = dumbActionsWithSubActions.groupBy { it.action.id }
    return DumbScenarioRecord(
        scenario = scenario,
        usage = listOfNotNull(stats),
        actions = dumbActions.map { action ->
            val strokes = groupsByActionId[action.id].orEmpty().flatMap { it.splitItems }
            DumbActionWithSubActions(action, strokes)
        },
    )
}
