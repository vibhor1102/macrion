/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.ui.common.computerate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ComputeRateEditorTest {
    @Test
    fun belowOnePerSecondUsesMinutesAndChangingTheUnitKeepsTheRate() {
        val editor = ComputeRateEditor(0.5)
        val original = editor.toUiState(0.5)
        assertEquals(ComputeRateUnitDropdownItem.Minute, original.unit)
        assertEquals(30.0, original.value, 0.0)

        editor.selectUnit(ComputeRateUnitDropdownItem.Second)
        val inSeconds = editor.toUiState(0.5)
        assertEquals(0.5, inSeconds.value, 0.0)
        assertEquals(1000.0, inSeconds.maxValue, 0.0)
    }

    @Test
    fun disablingAndReenablingRestoresTheLastRateInItsStoredUnit() {
        val editor = ComputeRateEditor(0.0)
        editor.selectUnit(ComputeRateUnitDropdownItem.Minute)
        val storedRate = checkNotNull(editor.rateFromInput(90.0))
        assertEquals(1.5, storedRate, 0.0)

        val disabled = editor.toggleRate(storedRate)
        assertFalse(editor.toUiState(disabled).isEnabled)
        assertEquals(90.0, editor.toUiState(disabled).value, 0.0)
        assertEquals(storedRate, editor.toggleRate(disabled), 0.0)
    }

    @Test
    fun invalidOrOutOfRangeInputLeavesThePreviousRateAvailable() {
        val editor = ComputeRateEditor(2.0)
        editor.selectUnit(ComputeRateUnitDropdownItem.Minute)
        listOf(Double.NaN, Double.POSITIVE_INFINITY, -1.0, 0.0, 60_001.0).forEach { value ->
            assertNull(editor.rateFromInput(value))
        }

        assertEquals(2.0, editor.toggleRate(0.0), 0.0)
        assertEquals(1000.0, checkNotNull(editor.rateFromInput(60_000.0)), 0.0)
    }
}
