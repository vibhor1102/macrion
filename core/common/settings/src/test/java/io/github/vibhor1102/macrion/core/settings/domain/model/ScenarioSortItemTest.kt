/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.core.settings.domain.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ScenarioSortItemTest {

    @Test
    fun `name sorting uses ascending and descending order`() {
        val scenarios = listOf(
            item(id = 1, name = "Bravo"),
            item(id = 2, name = "Alpha"),
        )

        assertEquals(
            listOf(2L, 1L),
            scenarios.sortedByScenarioSortSettings(settings(ScenarioSortType.NAME, inverted = false)) { it }.map { it.id },
        )
        assertEquals(
            listOf(1L, 2L),
            scenarios.sortedByScenarioSortSettings(settings(ScenarioSortType.NAME, inverted = true)) { it }.map { it.id },
        )
    }

    @Test
    fun `recent and most used sorting keep their homepage direction`() {
        val scenarios = listOf(
            item(id = 1, name = "Old", lastStartTimestamp = 10, startCount = 20),
            item(id = 2, name = "Recent", lastStartTimestamp = 20, startCount = 5),
        )

        assertEquals(
            listOf(2L, 1L),
            scenarios.sortedByScenarioSortSettings(settings(ScenarioSortType.RECENT, inverted = false)) { it }.map { it.id },
        )
        assertEquals(
            listOf(1L, 2L),
            scenarios.sortedByScenarioSortSettings(settings(ScenarioSortType.RECENT, inverted = true)) { it }.map { it.id },
        )
        assertEquals(
            listOf(1L, 2L),
            scenarios.sortedByScenarioSortSettings(settings(ScenarioSortType.MOST_USED, inverted = false)) { it }.map { it.id },
        )
        assertEquals(
            listOf(2L, 1L),
            scenarios.sortedByScenarioSortSettings(settings(ScenarioSortType.MOST_USED, inverted = true)) { it }.map { it.id },
        )
    }

    @Test
    fun `equal primary values use name and id as stable tie breakers`() {
        val scenarios = listOf(
            item(id = 2, name = "Same"),
            item(id = 1, name = "Same"),
        )

        assertEquals(
            listOf(1L, 2L),
            scenarios.sortedByScenarioSortSettings(settings(ScenarioSortType.NAME, inverted = false)) { it }.map { it.id },
        )
    }

    @Test
    fun `mixed legacy and advanced names follow the same sort preference`() {
        val scenarios = listOf(
            advanced(uuid = UUID_SECOND, name = "Delta"),
            item(id = 2, name = "Charlie"),
            advanced(uuid = UUID_FIRST, name = "Alpha"),
            item(id = 10, name = "Bravo"),
        )

        assertEquals(
            listOf("Alpha", "Bravo", "Charlie", "Delta"),
            scenarios.sortedByScenarioSortSettings(settings(ScenarioSortType.NAME, inverted = false)) { it }
                .map { it.name },
        )
        assertEquals(
            listOf("Delta", "Charlie", "Bravo", "Alpha"),
            scenarios.sortedByScenarioSortSettings(settings(ScenarioSortType.NAME, inverted = true)) { it }
                .map { it.name },
        )
    }

    @Test
    fun `advanced usage and recency participate in mixed sorting in either direction`() {
        val scenarios = listOf(
            advanced(uuid = UUID_FIRST, name = "Alpha", lastStartTimestamp = 40, startCount = 10),
            item(id = 10, name = "Bravo", lastStartTimestamp = 20, startCount = 30),
            advanced(uuid = UUID_SECOND, name = "Charlie", lastStartTimestamp = 30, startCount = 20),
            item(id = 2, name = "Delta", lastStartTimestamp = 10, startCount = 40),
        )

        assertEquals(
            listOf("Alpha", "Charlie", "Bravo", "Delta"),
            scenarios.sortedByScenarioSortSettings(settings(ScenarioSortType.RECENT, inverted = false)) { it }
                .map { it.name },
        )
        assertEquals(
            listOf("Delta", "Bravo", "Charlie", "Alpha"),
            scenarios.sortedByScenarioSortSettings(settings(ScenarioSortType.RECENT, inverted = true)) { it }
                .map { it.name },
        )
        assertEquals(
            listOf("Delta", "Bravo", "Charlie", "Alpha"),
            scenarios.sortedByScenarioSortSettings(settings(ScenarioSortType.MOST_USED, inverted = false)) { it }
                .map { it.name },
        )
        assertEquals(
            listOf("Alpha", "Charlie", "Bravo", "Delta"),
            scenarios.sortedByScenarioSortSettings(settings(ScenarioSortType.MOST_USED, inverted = true)) { it }
                .map { it.name },
        )
    }

    @Test
    fun `mixed ties stay stable by name and native identity regardless of input order`() {
        val scenarios = listOf(
            advanced(uuid = UUID_SECOND, name = "Same"),
            item(id = 10, name = "Same"),
            advanced(uuid = UUID_FIRST, name = "Same"),
            item(id = 2, name = "Same"),
            advanced(uuid = UUID_OTHER, name = "Another"),
        )
        val expected = listOf(scenarios[4], scenarios[3], scenarios[1], scenarios[2], scenarios[0])

        for (type in ScenarioSortType.entries) {
            for (inverted in listOf(false, true)) {
                // Only name descending changes the primary value here. All other values are tied.
                val order = if (type == ScenarioSortType.NAME && inverted) {
                    expected.drop(1) + expected.first()
                } else expected
                assertEquals(
                    order,
                    scenarios.sortedByScenarioSortSettings(settings(type, inverted)) { it },
                )
                assertEquals(
                    order,
                    scenarios.reversed().sortedByScenarioSortSettings(settings(type, inverted)) { it },
                )
            }
        }
    }

    private fun settings(type: ScenarioSortType, inverted: Boolean) = ScenarioSortSettings(
        type = type,
        inverted = inverted,
        showSmartScenario = true,
        showDumbScenario = true,
    )

    private fun item(
        id: Long,
        name: String,
        lastStartTimestamp: Long = 0,
        startCount: Long = 0,
    ) = ScenarioSortItem(id, name, lastStartTimestamp, startCount)

    private fun advanced(
        uuid: String,
        name: String,
        lastStartTimestamp: Long = 0,
        startCount: Long = 0,
    ) = ScenarioSortItem(uuid, name, lastStartTimestamp, startCount)

    private companion object {
        const val UUID_FIRST = "11111111-1111-4111-8111-111111111111"
        const val UUID_SECOND = "22222222-2222-4222-8222-222222222222"
        const val UUID_OTHER = "33333333-3333-4333-8333-333333333333"
    }
}
