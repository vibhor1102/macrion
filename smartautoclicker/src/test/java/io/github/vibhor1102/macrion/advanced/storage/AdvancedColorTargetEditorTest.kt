/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class AdvancedColorTargetEditorTest {
    @Test
    fun `replacing and adding colors retain stable keys order and unrelated targets`() {
        val targets = listOf(target("first"), target("ready"), target("last"))
        val replacement = targets[1].copy(name = "Start color", rgb = 0x112233,
            area = AdvancedScreenRect(30, 40, 60, 70), threshold = 13)
        val replaced = putAdvancedColorTarget(targets, replacement)

        assertEquals(listOf("first", "ready", "last"), replaced.map { it.id })
        assertEquals(replacement, replaced[1])
        assertSame(targets.first(), replaced.first())
        assertSame(targets.last(), replaced.last())
        assertEquals(target("ready"), targets[1])

        val added = putAdvancedColorTarget(replaced, target("new_color"))
        assertEquals(listOf("first", "ready", "last", "new_color"), added.map { it.id })
        assertEquals(3, replaced.size)
    }

    @Test
    fun `colors require an RGB value and a nonempty bounded reference area`() {
        val valid = target("ready")
        for (rgb in listOf(0, 0xFFFFFF)) {
            for (threshold in listOf(1, 20)) validateAdvancedColorTarget(valid.copy(rgb = rgb, threshold = threshold))
        }
        validateAdvancedColorTarget(valid.copy(frameWidth = Int.MAX_VALUE, frameHeight = Int.MAX_VALUE,
            area = AdvancedScreenRect(0, 0, Int.MAX_VALUE, Int.MAX_VALUE)))
        val invalid = listOf(
            valid.copy(rgb = -1), valid.copy(rgb = 0x1000000),
            valid.copy(threshold = 0), valid.copy(threshold = 21),
            valid.copy(frameWidth = 0), valid.copy(frameHeight = -1),
            valid.copy(area = AdvancedScreenRect(-1, 0, 20, 20)),
            valid.copy(area = AdvancedScreenRect(10, 20, 10, 40)),
            valid.copy(area = AdvancedScreenRect(10, 40, 30, 20)),
            valid.copy(area = AdvancedScreenRect(0, 0, 101, 80)),
            valid.copy(area = AdvancedScreenRect(0, 0, 100, 81)),
            valid.copy(id = "../escape"), valid.copy(id = "has spaces"),
            valid.copy(name = "  \n"), valid.copy(name = "x".repeat(161)),
        )
        invalid.forEach { candidate ->
            assertThrows(candidate.toString(), IllegalArgumentException::class.java) {
                validateAdvancedColorTarget(candidate)
            }
            assertThrows(IllegalArgumentException::class.java) { putAdvancedColorTarget(emptyList(), candidate) }
        }
    }

    @Test
    fun `put refuses duplicate malformed or oversized existing lists without changing them`() {
        val ready = target("ready")
        val invalidLists = listOf(
            listOf(ready, ready),
            listOf(ready, target("other").copy(rgb = -1)),
            List(65) { target("color_$it") },
        )
        invalidLists.forEach { targets ->
            val before = targets.toList()
            assertThrows(IllegalArgumentException::class.java) { putAdvancedColorTarget(targets, ready) }
            assertEquals(before, targets)
        }
        val atLimit = List(64) { target("color_$it") }
        assertEquals(64, putAdvancedColorTarget(atLimit, target("color_0").copy(rgb = 0)).size)
        assertThrows(IllegalArgumentException::class.java) { putAdvancedColorTarget(atLimit, target("new_color")) }
        assertEquals(64, atLimit.size)
    }

    private fun target(id: String) = AdvancedColorTarget(id, id, 0xAABBCC, 100, 80,
        AdvancedScreenRect(10, 20, 30, 40))
}
