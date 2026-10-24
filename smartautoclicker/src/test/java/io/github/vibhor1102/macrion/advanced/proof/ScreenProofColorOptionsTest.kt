/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import android.graphics.Color
import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenProofColorOptionsTest {
    private val target = AdvancedColorTarget("color", "Color", 0x123456, 100, 80,
        AdvancedScreenRect(10, 20, 30, 40), 7)

    @Test
    fun `stored region and threshold are defaults and one pixel overrides remain valid`() {
        val original = resolveScreenProofColorSearch(JSONObject(), target, 100, 80)
        assertEquals(Color.rgb(0x12, 0x34, 0x56), original.color)
        assertEquals(Rect(10, 20, 30, 40), original.area)
        assertEquals(7, original.threshold)
        val override = resolveScreenProofColorSearch(JSONObject().put("threshold", 3)
            .put("region", region(99, 79, 100, 80)), target, 100, 80)
        assertEquals(Rect(99, 79, 100, 80), override.area)
        assertEquals(3, override.threshold)
        assertEquals(original, resolveScreenProofColorSearch(JSONObject(), target, 100, 80))
    }

    @Test
    fun `reference dimensions adapt while explicit actual regions remain unchanged`() {
        for (dimensions in listOf(99 to 80, 100 to 79, 80 to 100)) {
            assertEquals(Rect(0, 0, 1, 1), resolveScreenProofColorSearch(JSONObject().put("region", region(0, 0, 1, 1)), target,
                dimensions.first, dimensions.second).area)
        }
        assertEquals(Rect(40, 40, 80, 80), resolveScreenProofColorSearch(JSONObject(), target, 240, 160).area)
    }

    @Test
    fun `color overrides reject coercion invalid shapes and outside pixels`() {
        val invalidRegions = listOf(
            JSONObject.NULL, true, "region", JSONObject(), region(0, 0, 0, 1), region(-1, 0, 1, 1),
            region(0, 0, 101, 80), region(0, 0, 100, 81), region(0, 0, 1, 1).put("left", false),
            region(0, 0, 1, 1).put("right", Long.MAX_VALUE), region(0, 0, 1, 1).put("scale", 1),
        )
        invalidRegions.forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                resolveScreenProofColorSearch(JSONObject().put("region", invalid), target, 100, 80)
            }
        }
        for (threshold in listOf(JSONObject.NULL, true, "5", 5.5, 0, 21, Long.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) {
                resolveScreenProofColorSearch(JSONObject().put("threshold", threshold), target, 100, 80)
            }
        }
        for (payload in listOf("""{"threshold":5.0}""", """{"threshold":5e0}""",
            """{"region":{"left":0.0,"top":0,"right":1,"bottom":1}}""")) {
            assertThrows(IllegalArgumentException::class.java) {
                resolveScreenProofColorSearch(JSONObject(payload), target, 100, 80)
            }
        }
    }

    private fun region(left: Int, top: Int, right: Int, bottom: Int): JSONObject = JSONObject()
        .put("left", left).put("top", top).put("right", right).put("bottom", bottom)
}
