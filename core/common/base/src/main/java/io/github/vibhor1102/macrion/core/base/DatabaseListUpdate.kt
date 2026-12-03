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
package io.github.vibhor1102.macrion.core.base

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.interfaces.EntityWithId
import io.github.vibhor1102.macrion.core.base.interfaces.Identifiable

/**
 * A prepared update for one collection of Room entities. Callers own the transaction that
 * includes this update and any related writes.
 */
class DatabaseListUpdate<Item : Identifiable, Entity : EntityWithId> internal constructor(
    internal val toBeAdded: List<Pair<Item, Entity>>,
    internal val toBeUpdated: List<Pair<Item, Entity>>,
    internal val toBeRemoved: List<Entity>,
) {
    suspend fun execute(
        addList: suspend (List<Entity>) -> List<Long>,
        updateList: suspend (List<Entity>) -> Unit,
        removeList: suspend (List<Entity>) -> Unit,
        onSuccess: (suspend (newIds: Map<Long, Long>, added: List<Item>, updated: List<Item>, removed: List<Entity>) -> Unit)? = null,
    ) {
        val insertedIds = addList(toBeAdded.map { it.second })
        check(insertedIds.size == toBeAdded.size && insertedIds.all { it > 0 }) {
            "Room did not insert every new item"
        }

        val newIdsMapping = mutableMapOf<Long, Long>()
        insertedIds.forEachIndexed { index, dbId ->
            toBeAdded[index].first.getDomainId()?.let { domainId -> newIdsMapping[domainId] = dbId }
        }

        updateList(toBeUpdated.map { it.second })
        removeList(toBeRemoved)

        onSuccess?.invoke(newIdsMapping, toBeAdded.map { it.first }, toBeUpdated.map { it.first }, toBeRemoved)
    }

    override fun toString(): String =
        "DatabaseListUpdate[added=${toBeAdded.size}, updated=${toBeUpdated.size}, removed=${toBeRemoved.size}]"
}

/**
 * Classify new items and match existing items to the Room rows already owned by this collection.
 * Preserve input order for writes and ID mapping. Reject a draft if an existing item no longer
 * belongs to the collection or if an identifier appears twice. In either case the caller must
 * roll back the transaction and keep the draft available.
 */
suspend fun <Item : Identifiable, Entity : EntityWithId> prepareDatabaseListUpdate(
    currentEntities: Collection<Entity>,
    newItems: Collection<Item>,
    mappingClosure: suspend (Item) -> Entity,
): DatabaseListUpdate<Item, Entity> {
    val remainingById = currentEntities.associateByTo(linkedMapOf()) { it.id }
    val added = mutableListOf<Pair<Item, Entity>>()
    val updated = mutableListOf<Pair<Item, Entity>>()
    val seenIds = mutableSetOf<Identifier>()
    for (item in newItems) {
        val id = item.id
        check(seenIds.add(id)) { "A draft item appears more than once: $id" }
        if (id.isInDatabase()) {
            check(remainingById.remove(id.databaseId) != null) {
                "Saved item ${id.databaseId} no longer belongs to this collection"
            }
        }

        val entity = mappingClosure(item)
        check(entity.id == id.databaseId) { "Mapping changed the database ID of draft item $id" }
        if (id.isInDatabase()) updated.add(item to entity)
        else added.add(item to entity)
    }

    return DatabaseListUpdate(added, updated, remainingById.values.toList())
}
