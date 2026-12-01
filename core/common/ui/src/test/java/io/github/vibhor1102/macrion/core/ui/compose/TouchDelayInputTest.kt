/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.ui.compose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TouchDelayInputTest {
    @Test fun separatesAnUnsetDelayFromAnInvalidEdit() {
        assertNull("".toOptionalTouchDelayMs())
        assertNull(" ".toOptionalTouchDelayMs())
        assertEquals(0L, "0".toOptionalTouchDelayMs())
        assertEquals(Long.MAX_VALUE, Long.MAX_VALUE.toString().toOptionalTouchDelayMs())
        assertEquals(-1L, "99999999999999999999".toOptionalTouchDelayMs())
        assertEquals(-1L, "invalid".toOptionalTouchDelayMs())
    }
}
