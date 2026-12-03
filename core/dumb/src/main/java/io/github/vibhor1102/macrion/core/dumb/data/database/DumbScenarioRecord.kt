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

import androidx.room.Embedded
import androidx.room.Relation

/** Room reads each action once, with any strokes attached to their parent action. */
data class DumbScenarioRecord(
    @Embedded val scenario: DumbScenarioEntity,
    @Relation(parentColumn = "id", entityColumn = "dumb_scenario_id")
    val usage: List<DumbScenarioStatsEntity>,
    @Relation(entity = DumbActionEntity::class, parentColumn = "id", entityColumn = "dumb_scenario_id")
    val actions: List<DumbActionWithSubActions>,
) {
    fun toSnapshot(): DumbScenarioWithActions = DumbScenarioWithActions(
        scenario = scenario,
        dumbActions = actions.map { it.action },
        stats = usage.combinedUsage(),
        dumbActionsWithSubActions = actions,
    )
}
