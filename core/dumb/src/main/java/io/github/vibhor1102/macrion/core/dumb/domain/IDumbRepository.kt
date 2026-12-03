/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.dumb.domain

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioWithActions
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenarioOverview

import kotlinx.coroutines.flow.Flow

interface IDumbRepository {

    val scenarioOverviews: Flow<List<DumbScenarioOverview>>

    suspend fun getDumbScenario(dbId: Long): DumbScenario?

    fun getDumbScenarioFlow(dbId: Long): Flow<DumbScenario?>

    suspend fun getScenarioName(dbId: Long): String?

    fun observeScenarioName(dbId: Long): Flow<String?>

    fun getAllDumbActionsFlowExcept(scenarioDbId: Long): Flow<List<DumbAction>>
    fun observeHasActionsInOtherScenarios(scenarioId: Long): Flow<Boolean>

    suspend fun addDumbScenario(scenario: DumbScenario)

    suspend fun addDumbScenarioCopy(scenario: DumbScenarioWithActions): Long?

    suspend fun addDumbScenarioCopy(scenarioId: Long, copyName: String): Long?

    suspend fun updateDumbScenario(scenario: DumbScenario)

    suspend fun deleteDumbScenario(scenarioId: Identifier)

    suspend fun markAsUsed(scenarioId: Identifier)
}
