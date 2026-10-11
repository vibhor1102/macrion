/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.overlays.menu

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OverlayIdleTimerTest {
    @Test fun `state refreshes do not postpone idle tucking`() = runTest {
        var tucked = 0
        val timer = OverlayIdleTimer(backgroundScope) { tucked++ }
        timer.update(true, 1_000)
        advanceTimeBy(600)
        timer.update(true, 1_000)
        advanceTimeBy(400); runCurrent()
        assertEquals(1, tucked)
    }

    @Test fun `interaction or Home reveal grants a full new idle interval`() = runTest {
        var tucked = 0
        val timer = OverlayIdleTimer(backgroundScope) { tucked++ }
        timer.update(true, 1_000)
        advanceTimeBy(900)
        timer.restart()
        advanceTimeBy(900); runCurrent()
        assertEquals(0, tucked)
        advanceTimeBy(100); runCurrent()
        assertEquals(1, tucked)
    }

    @Test fun `running hidden tucked or disabled menus cancel pending idle tucking`() = runTest {
        var tucked = 0
        val timer = OverlayIdleTimer(backgroundScope) { tucked++ }
        repeat(4) {
            timer.update(true, 1_000)
            advanceTimeBy(500)
            timer.update(false, 1_000)
            advanceTimeBy(2_000); runCurrent()
            assertEquals(0, tucked)
        }
        timer.update(true, 1_000)
        advanceTimeBy(1_000); runCurrent()
        assertEquals(1, tucked)
    }

    @Test fun `changing the configured delay replaces the pending deadline`() = runTest {
        var tucked = 0
        val timer = OverlayIdleTimer(backgroundScope) { tucked++ }
        timer.update(true, 1_000)
        advanceTimeBy(800)
        timer.update(true, 2_000)
        advanceTimeBy(1_999); runCurrent()
        assertEquals(0, tucked)
        advanceTimeBy(1); runCurrent()
        assertEquals(1, tucked)
    }
}
