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

import android.os.Build

import io.github.vibhor1102.macrion.core.base.identifier.DATABASE_ID_INSERTION
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.interfaces.EntityWithId
import io.github.vibhor1102.macrion.core.base.interfaces.Identifiable

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Tests for the [DatabaseListUpdate]. */
@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class DatabaseListUpdateTests {

    private data class Item(
        override val id: Identifier,
    ) : Identifiable

    private data class Entity(
        override val id: Long,
    ) : EntityWithId

    private fun Item.toEntity(): Entity =
        Entity(id.databaseId)

    @Test
    fun emptyLists() = runTest {
        val oldEntities = emptyList<Entity>()
        val newItems = emptyList<Item>()

        val update = prepareDatabaseListUpdate(oldEntities, newItems) { it.toEntity() }

        assertTrue("ToBeAdded should be empty", update.toBeAdded.isEmpty())
        assertTrue("ToBeUpdated should be empty", update.toBeUpdated.isEmpty())
        assertTrue("ToBeRemoved should be empty", update.toBeRemoved.isEmpty())
    }

    @Test
    fun onlyAdd() = runTest {
        val oldEntities = emptyList<Entity>()
        val newItems = listOf(Item(Identifier(tempId = 1)), Item(Identifier(tempId = 2)), Item(Identifier(tempId = 3)))

        val update = prepareDatabaseListUpdate(oldEntities, newItems) { it.toEntity() }

        assertEquals("ToBeAdded should be containing all new items", newItems.size, update.toBeAdded.size)
        assertTrue("ToBeUpdated should be empty", update.toBeUpdated.isEmpty())
        assertTrue("ToBeRemoved should be empty", update.toBeRemoved.isEmpty())
    }

    @Test
    fun onlyUpdate() = runTest {
        val oldEntities = listOf(Entity(1), Entity(2), Entity(3))
        val updateItems = listOf(Item(Identifier(databaseId = 1)), Item(Identifier(databaseId = 2)), Item(Identifier(databaseId = 3)))

        val update = prepareDatabaseListUpdate(oldEntities, updateItems) { it.toEntity() }

        assertTrue("ToBeAdded should be empty", update.toBeAdded.isEmpty())
        assertEquals("ToBeUpdated should be contains all new items", updateItems.size, update.toBeUpdated.size)
        assertTrue("ToBeRemoved should be empty", update.toBeRemoved.isEmpty())
    }

    @Test
    fun onlyRemove() = runTest {
        val oldEntities = listOf(Entity(1), Entity(2), Entity(3))
        val newItems = emptyList<Item>()

        val update = prepareDatabaseListUpdate(oldEntities, newItems) { it.toEntity() }

        assertTrue("ToBeAdded should be empty", update.toBeAdded.isEmpty())
        assertTrue("ToBeUpdated should be empty", update.toBeUpdated.isEmpty())
        assertEquals("ToBeRemoved should be contains all new items", oldEntities.size, update.toBeRemoved.size)
    }

    @Test
    fun allAtOnce() = runTest {
        val deletedId = 47L
        val updatedId = 56L
        val oldEntities = listOf(Entity(deletedId), Entity(updatedId))
        val newItems = listOf(Item(Identifier(tempId = 1)), Item(Identifier(databaseId = updatedId)))

        val update = prepareDatabaseListUpdate(oldEntities, newItems) { it.toEntity() }

        assertEquals("ToBeAdded is invalid", DATABASE_ID_INSERTION, update.toBeAdded.first().second.id)
        assertEquals("ToBeUpdated is invalid", updatedId, update.toBeUpdated.first().second.id)
        assertEquals("ToBeRemoved is invalid", deletedId, update.toBeRemoved[0].id)
    }

    @Test
    fun preservesWriteOrder() = runTest {
        val current = listOf(Entity(4), Entity(3), Entity(2), Entity(1))
        val desired = listOf(Item(Identifier(databaseId = 1)), Item(Identifier(databaseId = 3)))

        val update = prepareDatabaseListUpdate(current, desired) { it.toEntity() }

        assertEquals(listOf(1L, 3L), update.toBeUpdated.map { (_, entity) -> entity.id })
        assertEquals(listOf(4L, 2L), update.toBeRemoved.map { it.id })
        assertTrue(update.toBeAdded.isEmpty())
    }

    @Test
    fun rejectsAnUnknownSavedIdAndDuplicateSavedOrTemporaryIds() = runTest {
        val current = listOf(Entity(1))
        val saved = Item(Identifier(databaseId = 1))
        val draft = Item(Identifier(tempId = 1))
        val invalidLists = listOf(
            listOf(Item(Identifier(databaseId = 99))),
            listOf(saved, saved),
            listOf(draft, draft),
        )

        invalidLists.forEach { desired ->
            val failure = runCatching {
                prepareDatabaseListUpdate(current, desired) { it.toEntity() }
            }.exceptionOrNull()
            assertTrue("Expected to reject $desired", failure is IllegalStateException)
        }
    }

    @Test
    fun idMapping() = runTest {
        val tempIdentifier1 = Identifier(tempId = 1)
        val tempIdentifier2 = Identifier(tempId = 2)
        val mappedDbId1 = 11L
        val mappedDbId2 = 12L
        val oldItems = emptyList<Entity>()
        val newItems = listOf(Item(tempIdentifier1), Item(tempIdentifier2))

        val update = prepareDatabaseListUpdate(oldItems, newItems) { it.toEntity() }
        update.execute(
            addList = { _ -> listOf(mappedDbId1, mappedDbId2) },
            updateList = { },
            removeList = { },
            onSuccess = { newIds, added, updated, removed ->
                assertEquals("added invalid size", newItems.size, added.size)
                assertTrue("updated should be empty", updated.isEmpty())
                assertTrue("removed should be empty", removed.isEmpty())

                assertEquals("invalid mapped id 1", mappedDbId1, newIds[tempIdentifier1.tempId])
                assertEquals("invalid mapped id 2", mappedDbId2, newIds[tempIdentifier2.tempId])
            }
        )
    }
}
