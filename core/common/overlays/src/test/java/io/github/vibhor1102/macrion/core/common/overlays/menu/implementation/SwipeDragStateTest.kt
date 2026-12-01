/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.overlays.menu.implementation

import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SwipeDragStateTest {
    @Test
    fun cancellationRestoresTheInitialSwipeAndIgnoresTheOldRelease() {
        val original = SwipeDescription(from = null, to = null, swipeDurationMs = 50)
        val restored = mutableListOf<SwipeDescription>()
        val transitions = mutableListOf<Boolean>()
        val state = SwipeDragState({ restored.add(it) }, { transitions.add(it) })
        val interrupted = state.start(original)
        state.cancel()
        val next = state.start(original.copy(swipeDurationMs = 100))

        state.finish(interrupted, released = true)
        assertTrue(state.owns(next))
        assertEquals(listOf(original), restored)
        assertEquals(listOf(true, false, true), transitions)
    }

    @Test
    fun releasingACompletedDragKeepsTheEditedSwipe() {
        val original = SwipeDescription(from = null, to = null, swipeDurationMs = 50)
        val restored = mutableListOf<SwipeDescription>()
        val transitions = mutableListOf<Boolean>()
        val state = SwipeDragState({ restored.add(it) }, { transitions.add(it) })
        val finished = state.start(original)

        state.finish(finished, released = true)
        state.cancel()
        assertFalse(state.owns(finished))
        assertTrue(restored.isEmpty())
        assertEquals(listOf(true, false), transitions)
    }
}
