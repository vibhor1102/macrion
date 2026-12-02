/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.localservice

import io.github.vibhor1102.macrion.core.session.domain.LocalAccessibilityService
import io.github.vibhor1102.macrion.core.session.impl.LocalAccessibilityServiceConnectionImpl
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAccessibilityServiceConnectionTest {
    @Test
    fun aLateDisconnectCannotClearTheReplacementConnection() {
        val connection = LocalAccessibilityServiceConnectionImpl()
        val previous = mockk<LocalAccessibilityService>()
        val replacement = mockk<LocalAccessibilityService>()

        connection.onAccessibilityServiceStarted(previous)
        connection.onAccessibilityServiceStarted(replacement)

        assertFalse(connection.onAccessibilityServiceStopped(previous))
        assertSame(replacement, connection.getLocalService())
        assertTrue(connection.onAccessibilityServiceStopped(replacement))
        assertNull(connection.getLocalService())
        assertFalse(connection.onAccessibilityServiceStopped(replacement))
    }
}
