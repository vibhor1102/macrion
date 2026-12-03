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
package io.github.vibhor1102.macrion.core.domain.data

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.Click

/** Maps temporary draft IDs after their Room rows are inserted. Each item kind has its own ID space. */
internal class ScenarioUpdateState {

    private val eventIds = mutableMapOf<Long, Long>()
    private val conditionIds = mutableMapOf<Long, Long>()
    private val actionIds = mutableMapOf<Long, Long>()

    fun addEventIdMapping(tempId: Long, databaseId: Long) =
        eventIds.register(tempId, databaseId, "event")

    fun getEventDbId(identifier: Identifier?): Long =
        eventIds.resolve(identifier, "event")

    fun addConditionIdMapping(tempId: Long, databaseId: Long) =
        conditionIds.register(tempId, databaseId, "condition")

    fun getClickOnConditionDatabaseId(action: Action): Long? =
        (action as? Click)?.clickOnConditionId?.let(::getConditionDbId)

    fun getConditionDbId(identifier: Identifier): Long =
        conditionIds.resolve(identifier, "condition")

    fun addActionIdMapping(tempId: Long, databaseId: Long) =
        actionIds.register(tempId, databaseId, "action")

    fun getActionDbId(identifier: Identifier): Long =
        actionIds.resolve(identifier, "action")

    private fun MutableMap<Long, Long>.register(tempId: Long, databaseId: Long, kind: String) {
        check(putIfAbsent(tempId, databaseId) == null) { "Duplicate temporary $kind ID $tempId" }
    }

    private fun Map<Long, Long>.resolve(identifier: Identifier?, kind: String): Long {
        val id = checkNotNull(identifier) { "Missing $kind identifier" }
        val tempId = id.tempId ?: return id.databaseId
        return checkNotNull(this[tempId]) { "No saved $kind for temporary ID $tempId" }
    }
}
