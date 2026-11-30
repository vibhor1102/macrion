/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.base

import io.github.vibhor1102.macrion.core.base.extensions.reorderedByIds
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.interfaces.Identifiable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReorderedItemsTests {
    private data class Item(override val id: Identifier, val name: String) : Identifiable

    private val saved = Item(Identifier(databaseId = 1), "Edited in the current draft")
    private val new = Item(Identifier(tempId = 1), "New action")

    @Test
    fun usesCurrentValuesAndKeepsDatabaseAndDraftIdsDistinct() {
        val items = listOf(saved, new)

        assertEquals(listOf(new, saved), items.reorderedByIds(listOf(new.id, saved.id)))
    }

    @Test
    fun rejectsOrdersWithMissingUnknownOrRepeatedIds() {
        val items = listOf(saved, new)

        assertNull(items.reorderedByIds(listOf(saved.id)))
        assertNull(items.reorderedByIds(listOf(saved.id, Identifier(databaseId = 2))))
        assertNull(items.reorderedByIds(listOf(saved.id, saved.id)))
    }
}
