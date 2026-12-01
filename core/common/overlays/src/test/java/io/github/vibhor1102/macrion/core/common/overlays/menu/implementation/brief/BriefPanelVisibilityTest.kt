/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BriefPanelVisibilityTest {
    @Test
    fun anExpiredDelayCannotHideThePanelDuringOrAfterANewTap() {
        val panel = BriefPanelVisibility()
        panel.reveal()
        val oldDelay = checkNotNull(panel.idleRevision)

        panel.onPointerDown()
        assertNull(panel.idleRevision)
        panel.onIdleTimeout(oldDelay)
        assertTrue(panel.isVisible)

        panel.onPointerUp()
        panel.onIdleTimeout(oldDelay)
        assertTrue(panel.isVisible)
        panel.onIdleTimeout(checkNotNull(panel.idleRevision))
        assertFalse(panel.isVisible)
    }

    @Test
    fun aScrollCallbackCannotReopenAnExplicitlyHiddenPanel() {
        val panel = BriefPanelVisibility()
        panel.reveal()
        val oldDelay = checkNotNull(panel.idleRevision)
        panel.setScrolling(true)
        panel.onIdleTimeout(oldDelay)
        assertTrue(panel.isVisible)
        assertNull(panel.idleRevision)

        panel.hide()
        panel.setScrolling(true)
        panel.setScrolling(false)
        assertFalse(panel.isVisible)
        assertNull(panel.idleRevision)
    }

    @Test
    fun reenablingAutoHideStartsAFreshDelay() {
        val panel = BriefPanelVisibility()
        panel.reveal()
        val oldDelay = checkNotNull(panel.idleRevision)
        panel.setAutoHideEnabled(false)
        assertNull(panel.idleRevision)
        panel.setAutoHideEnabled(true)

        panel.onIdleTimeout(oldDelay)
        assertTrue(panel.isVisible)
        panel.onIdleTimeout(checkNotNull(panel.idleRevision))
        assertFalse(panel.isVisible)
    }
}
