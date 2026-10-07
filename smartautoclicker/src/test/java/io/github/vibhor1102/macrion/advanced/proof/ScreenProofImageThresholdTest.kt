/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenProofImageThresholdTest {
    @Test
    fun `an omitted threshold inherits the supplied run target default`() {
        val request = JSONObject().put("target", "ready")
        assertEquals(5, resolveScreenProofImageThreshold(request, 5))
        assertEquals(12, resolveScreenProofImageThreshold(request, 12))
    }

    @Test
    fun `an explicit override stays fixed when the target default changes`() {
        val request = JSONObject().put("target", "ready").put("threshold", 1)
        assertEquals(1, resolveScreenProofImageThreshold(request, 5))
        assertEquals(1, resolveScreenProofImageThreshold(request, 12))
        assertEquals(20, resolveScreenProofImageThreshold(JSONObject().put("threshold", 20L), 5))
    }

    @Test
    fun `malformed overrides are errors rather than a silently coerced option`() {
        for (invalid in listOf(JSONObject.NULL, true, "5", 5.0, 0, -1, 21, Long.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) {
                resolveScreenProofImageThreshold(JSONObject().put("threshold", invalid), 5)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            resolveScreenProofImageThreshold(JSONObject(), 0)
        }
    }
}
