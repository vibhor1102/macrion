/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.storage

import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import org.junit.Assert.*
import org.junit.Test

class AdvancedNumberTargetTest {
    private val target = AdvancedNumberTarget("balance", "Balance", 100, 200, AdvancedScreenRect(0, 0, 100, 100))

    @Test
    fun `zero negative values and exact comparison boundaries agree with Smart semantics`() {
        val equal = target.copy(comparison = ComparisonOperation.EQUALS, value = 0.0)
        assertTrue(equal.accepts(0.0))
        assertTrue(equal.accepts(5e-10))
        assertFalse(equal.accepts(2e-9))
        assertFalse(equal.accepts(Double.NaN))
        assertFalse(equal.accepts(Double.POSITIVE_INFINITY))
        assertFalse(target.copy(comparison = ComparisonOperation.GREATER, value = -1.0).accepts(-1.0))
        assertTrue(target.copy(comparison = ComparisonOperation.GREATER_OR_EQUALS, value = -1.0).accepts(-1.0))
        assertFalse(target.copy(comparison = ComparisonOperation.LOWER, value = -1.0).accepts(-1.0))
        assertTrue(target.copy(comparison = ComparisonOperation.LOWER_OR_EQUALS, value = -1.0).accepts(-1.0))
    }

    @Test
    fun `invalid comparisons confidence and screen regions are rejected before persistence`() {
        for (invalid in listOf(target.copy(value = Double.NaN), target.copy(value = Double.POSITIVE_INFINITY),
            target.copy(minConfidence = -1), target.copy(minConfidence = 101),
            target.copy(area = AdvancedScreenRect(0, 0, 101, 100)), target.copy(area = AdvancedScreenRect(5, 0, 5, 100)))) {
            assertThrows(IllegalArgumentException::class.java) { putAdvancedNumberTarget(emptyList(), invalid) }
        }
        val numbers = putAdvancedNumberTarget(emptyList(), target)
        assertEquals(listOf(target.copy(value = -2.0)), putAdvancedNumberTarget(numbers, target.copy(value = -2.0)))
        assertEquals(listOf(target), numbers)
    }
}
