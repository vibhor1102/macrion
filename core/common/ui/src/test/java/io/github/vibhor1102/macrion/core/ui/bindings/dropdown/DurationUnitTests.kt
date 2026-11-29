/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.ui.bindings.dropdown

import org.junit.Assert.assertEquals
import org.junit.Test

class DurationUnitTests {
    @Test
    fun overflowingSecondsCannotBecomeAValidShortDuration() {
        assertEquals(-1L, 18_446_744_073_709_552L.toDurationMs(TimeUnitDropDownItem.Seconds))
        assertEquals(Long.MAX_VALUE, Long.MAX_VALUE.toDurationMs(TimeUnitDropDownItem.Milliseconds))
    }

    @Test
    fun exactlyRepresentableDurationsKeepTheirLargestWholeUnit() {
        val durationMs = 120_000L
        val unit = durationMs.findAppropriateTimeUnit()

        assertEquals(TimeUnitDropDownItem.Minutes, unit)
        assertEquals("2", unit.formatDuration(durationMs))
        assertEquals(durationMs, 2L.toDurationMs(unit))
        assertEquals(TimeUnitDropDownItem.Milliseconds, 0L.findAppropriateTimeUnit())
    }
}
