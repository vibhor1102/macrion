/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdvancedMacroNotificationStateTest {
    private val ready = AdvancedMacroNotificationState("macro-a", "Battle", AdvancedMacroNotificationPhase.READY, canPlay = true)

    @Test
    fun `loaded overlay offers Play and Close while running offers Stop run and Close`() {
        assertEquals(listOf(AdvancedMacroNotificationAction.PLAY, AdvancedMacroNotificationAction.CLOSE_OVERLAY), ready.actions)
        assertEquals(listOf(AdvancedMacroNotificationAction.STOP_RUN, AdvancedMacroNotificationAction.CLOSE_OVERLAY),
            ready.copy(phase = AdvancedMacroNotificationPhase.RUNNING).actions)
    }

    @Test
    fun `editing saving and capture can suppress Play without removing Close`() {
        assertEquals(listOf(AdvancedMacroNotificationAction.CLOSE_OVERLAY), ready.copy(canPlay = false).actions)
    }

    @Test
    fun `loading and stopping offer Close without restarting the worker`() {
        for (phase in listOf(AdvancedMacroNotificationPhase.LOADING, AdvancedMacroNotificationPhase.STOPPING)) {
            assertEquals(listOf(AdvancedMacroNotificationAction.CLOSE_OVERLAY), ready.copy(phase = phase).actions)
        }
    }

    @Test
    fun `unloaded rejects every action`() {
        val state = ready.copy(phase = AdvancedMacroNotificationPhase.UNLOADED)
        assertTrue(state.actions.isEmpty())
        for (action in AdvancedMacroNotificationAction.entries) assertNull(authorize(action, state = state))
    }

    @Test
    fun `closing retains idempotent Close for cleanup retry without allowing Play or Stop`() {
        val state = ready.copy(phase = AdvancedMacroNotificationPhase.CLOSING)
        assertEquals(listOf(AdvancedMacroNotificationAction.CLOSE_OVERLAY), state.actions)
        assertEquals(AdvancedMacroNotificationAction.CLOSE_OVERLAY, authorize(AdvancedMacroNotificationAction.CLOSE_OVERLAY, state = state))
        assertNull(authorize(AdvancedMacroNotificationAction.PLAY, state = state))
        assertNull(authorize(AdvancedMacroNotificationAction.STOP_RUN, state = state))
    }

    @Test
    fun `current session can play stop its run and close its overlay`() {
        assertEquals(AdvancedMacroNotificationAction.PLAY, authorize(AdvancedMacroNotificationAction.PLAY))
        assertEquals(AdvancedMacroNotificationAction.STOP_RUN,
            authorize(AdvancedMacroNotificationAction.STOP_RUN, state = ready.copy(phase = AdvancedMacroNotificationPhase.RUNNING)))
        assertEquals(AdvancedMacroNotificationAction.CLOSE_OVERLAY, authorize(AdvancedMacroNotificationAction.CLOSE_OVERLAY))
    }

    @Test
    fun `old notification cannot control a different macro`() {
        for (action in AdvancedMacroNotificationAction.entries) {
            assertNull(authorize(action, requestedMacro = "macro-b"))
        }
    }

    @Test
    fun `old notification cannot control a reload of the same macro`() {
        assertNull(authorize(AdvancedMacroNotificationAction.CLOSE_OVERLAY, requestedToken = "previous-load"))
        assertFalse(AdvancedMacroNotificationAuthority.isCurrentSession("macro-a", "previous-load", "macro-a", "current-load"))
    }

    @Test
    fun `missing or blank identity never authorizes controls`() {
        for (missing in listOf(null, "", " ")) {
            assertNull(authorize(AdvancedMacroNotificationAction.PLAY, requestedToken = missing))
            assertNull(authorize(AdvancedMacroNotificationAction.CLOSE_OVERLAY, requestedMacro = missing))
        }
        assertNull(AdvancedMacroNotificationAuthority.authorize(
            AdvancedMacroNotificationRequest("macro-a", "current-load", AdvancedMacroNotificationAction.CLOSE_OVERLAY), ready, null))
    }

    @Test
    fun `queued Play rechecks whether editor or capture has become busy`() {
        assertNull(authorize(AdvancedMacroNotificationAction.PLAY, state = ready.copy(canPlay = false)))
        assertNull(authorize(AdvancedMacroNotificationAction.PLAY, state = ready.copy(phase = AdvancedMacroNotificationPhase.RUNNING)))
    }

    @Test
    fun `queued Stop is ignored after the run finishes while Close remains available`() {
        assertNull(authorize(AdvancedMacroNotificationAction.STOP_RUN))
        assertEquals(AdvancedMacroNotificationAction.CLOSE_OVERLAY, authorize(AdvancedMacroNotificationAction.CLOSE_OVERLAY))
    }

    @Test
    fun `opening notification also requires exact loaded identity`() {
        assertTrue(AdvancedMacroNotificationAuthority.isCurrentSession("macro-a", "current-load", "macro-a", "current-load"))
        assertFalse(AdvancedMacroNotificationAuthority.isCurrentSession("macro-a", "current-load", null, "current-load"))
    }

    private fun authorize(
        action: AdvancedMacroNotificationAction,
        requestedMacro: String? = "macro-a",
        requestedToken: String? = "current-load",
        state: AdvancedMacroNotificationState = ready,
    ) = AdvancedMacroNotificationAuthority.authorize(
        AdvancedMacroNotificationRequest(requestedMacro, requestedToken, action), state, "current-load",
    )
}
