/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRAlphabet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class AdvancedTextTargetEditorTest {
    @Test
    fun `replacing and adding text retain stable keys order and unrelated targets`() {
        val targets = listOf(target("first"), target("ready"), target("last"))
        val replacement = targets[1].copy(name = "Start text", text = "Start",
            area = AdvancedScreenRect(30, 40, 60, 70), alphabet = OCRAlphabet.CYRILLIC,
            minSimilarity = 85)
        val replaced = putAdvancedTextTarget(targets, replacement)

        assertEquals(listOf("first", "ready", "last"), replaced.map { it.id })
        assertSame(replacement, replaced[1])
        assertSame(targets.first(), replaced.first())
        assertSame(targets.last(), replaced.last())
        assertEquals(target("ready"), targets[1])

        val addedTarget = target("new_text")
        val added = putAdvancedTextTarget(replaced, addedTarget)
        assertEquals(listOf("first", "ready", "last", "new_text"), added.map { it.id })
        replaced.indices.forEach { index -> assertSame(replaced[index], added[index]) }
        assertSame(addedTarget, added.last())
        assertEquals(3, replaced.size)
    }

    @Test
    fun `text defaults support full frame and all alphabets with inclusive similarity limits`() {
        val defaults = AdvancedTextTarget("ready", "Ready", "Start", 100, 80)
        assertNull(defaults.area)
        assertEquals(OCRAlphabet.LATIN, defaults.alphabet)
        assertEquals(90, defaults.minSimilarity)
        validateAdvancedTextTarget(defaults)

        OCRAlphabet.entries.forEach { alphabet ->
            for (similarity in listOf(80, 95)) {
                val candidate = defaults.copy(alphabet = alphabet, minSimilarity = similarity)
                validateAdvancedTextTarget(candidate)
                assertEquals(candidate, putAdvancedTextTarget(emptyList(), candidate).single())
            }
        }
        val validBounds = listOf(
            defaults.copy(area = AdvancedScreenRect(0, 0, 100, 80)),
            defaults.copy(area = AdvancedScreenRect(99, 79, 100, 80)),
            defaults.copy(frameWidth = 1, frameHeight = 1, area = AdvancedScreenRect(0, 0, 1, 1)),
            defaults.copy(frameWidth = Int.MAX_VALUE, frameHeight = Int.MAX_VALUE,
                area = AdvancedScreenRect(0, 0, Int.MAX_VALUE, Int.MAX_VALUE)),
            defaults.copy(id = "A-z_09", name = "x".repeat(160), text = "x".repeat(512)),
            defaults.copy(id = "x".repeat(64), text = "  Start\nContinue  "),
        )
        validBounds.forEach { candidate ->
            validateAdvancedTextTarget(candidate)
            assertEquals(candidate, putAdvancedTextTarget(emptyList(), candidate).single())
        }
    }

    @Test
    fun `invalid text metadata cannot be validated or inserted`() {
        val valid = target("ready")
        val invalid = listOf(
            valid.copy(text = ""), valid.copy(text = "  \n\t"),
            valid.copy(text = "x".repeat(513)), valid.copy(text = "Start\u0000Continue"),
            valid.copy(id = ""), valid.copy(id = "../escape"), valid.copy(id = "has spaces"),
            valid.copy(id = "x".repeat(65)), valid.copy(id = "text.key"),
            valid.copy(name = ""), valid.copy(name = "  \n"), valid.copy(name = "x".repeat(161)),
            valid.copy(frameWidth = 0), valid.copy(frameWidth = -1),
            valid.copy(frameHeight = 0), valid.copy(frameHeight = -1),
            valid.copy(frameWidth = 0, area = null), valid.copy(frameHeight = -1, area = null),
            valid.copy(area = AdvancedScreenRect(-1, 0, 20, 20)),
            valid.copy(area = AdvancedScreenRect(0, -1, 20, 20)),
            valid.copy(area = AdvancedScreenRect(10, 20, 10, 40)),
            valid.copy(area = AdvancedScreenRect(10, 20, 30, 20)),
            valid.copy(area = AdvancedScreenRect(30, 20, 10, 40)),
            valid.copy(area = AdvancedScreenRect(10, 40, 30, 20)),
            valid.copy(area = AdvancedScreenRect(0, 0, 101, 80)),
            valid.copy(area = AdvancedScreenRect(0, 0, 100, 81)),
            valid.copy(minSimilarity = 79), valid.copy(minSimilarity = 96),
            valid.copy(minSimilarity = 100),
        )
        val targets = mutableListOf(valid)
        invalid.forEach { candidate ->
            assertThrows(candidate.toString(), IllegalArgumentException::class.java) {
                validateAdvancedTextTarget(candidate)
            }
            assertThrows(candidate.toString(), IllegalArgumentException::class.java) {
                putAdvancedTextTarget(targets, candidate)
            }
            assertEquals(listOf(valid), targets)
            assertSame(valid, targets.single())
        }
    }

    @Test
    fun `put refuses duplicate malformed or oversized existing lists without changing them`() {
        val ready = target("ready")
        val invalidLists = listOf(
            mutableListOf(ready, ready),
            mutableListOf(ready, target("other").copy(text = "")),
            MutableList(65) { target("text_$it") },
        )
        invalidLists.forEach { targets ->
            val before = targets.toList()
            assertThrows(IllegalArgumentException::class.java) { putAdvancedTextTarget(targets, ready) }
            assertEquals(before, targets)
            before.indices.forEach { index -> assertSame(before[index], targets[index]) }
        }

        val atLimit = MutableList(64) { target("text_$it") }
        val before = atLimit.toList()
        val replacement = atLimit.first().copy(text = "Updated")
        val updated = putAdvancedTextTarget(atLimit, replacement)
        assertEquals(64, updated.size)
        assertEquals(before.map { it.id }, updated.map { it.id })
        assertSame(replacement, updated.first())
        (1 until atLimit.size).forEach { index -> assertSame(atLimit[index], updated[index]) }
        assertThrows(IllegalArgumentException::class.java) { putAdvancedTextTarget(atLimit, target("new_text")) }
        assertEquals(before, atLimit)
        before.indices.forEach { index -> assertSame(before[index], atLimit[index]) }
    }

    private fun target(id: String) = AdvancedTextTarget(id, id, "Start", 100, 80,
        AdvancedScreenRect(10, 20, 30, 40))
}
