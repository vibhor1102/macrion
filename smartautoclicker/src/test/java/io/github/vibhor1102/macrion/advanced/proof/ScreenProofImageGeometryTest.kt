/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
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
class ScreenProofImageGeometryTest {
    @Test
    fun `a captured crop retains its natural size and can search the whole display`() {
        val result = resolve(geometry = geometry())
        assertEquals(8, result.templateWidth)
        assertEquals(6, result.templateHeight)
        assertEquals(Rect(0, 0, 100, 80), result.area)
    }

    @Test
    fun `the target search default and a per-use override remain independent`() {
        val target = geometry(searchArea = AdvancedScreenRect(20, 10, 70, 60))
        assertEquals(Rect(20, 10, 70, 60), resolve(geometry = target).area)
        val arguments = JSONObject().put("region", region(70, 60, 100, 80))
        assertEquals(Rect(70, 60, 100, 80), resolve(arguments, target).area)
        assertEquals(AdvancedScreenRect(20, 10, 70, 60), target.searchArea)
        assertEquals(Rect(20, 10, 70, 60), resolve(geometry = target).area)
    }

    @Test fun `an actual region override replaces an offscreen mapped default`() {
        val target = geometry(searchArea = AdvancedScreenRect(0, 0, 8, 6))
        val args = JSONObject().put("region", region(20, 20, 40, 40))
        val mapped = resolveScreenProofImageSearch(args, target, 100, 100, 8, 6, Rect(0, 0, 100, 100))
        assertEquals(Rect(20, 20, 40, 40), mapped.area)
        assertEquals(10, mapped.templateWidth)
        assertEquals(8, mapped.templateHeight)
        assertThrows(IllegalArgumentException::class.java) {
            resolveScreenProofImageSearch(JSONObject(), target, 100, 100, 8, 6, Rect(0, 0, 100, 100))
        }
    }

    @Test
    fun `legacy diagnostic assets preserve the original scaled template and bounds`() {
        val result = resolve(geometry = null)
        assertEquals(20, result.templateWidth)
        assertEquals(15, result.templateHeight)
        assertEquals(Rect(10, 20, 30, 35), result.area)
        assertEquals(Rect(0, 0, 100, 80), resolve(JSONObject().put("region", region(0, 0, 100, 80)), null).area)
    }

    @Test
    fun `invalid reference frame or encoded crop dimensions are errors`() {
        for (invalid in listOf(
            geometry().copy(frameWidth = 0),
            geometry().copy(frameHeight = 0),
            geometry().copy(captureArea = AdvancedScreenRect(2, 3, 11, 9)),
            geometry().copy(captureArea = AdvancedScreenRect(-1, 3, 7, 9)),
            geometry().copy(captureArea = AdvancedScreenRect(95, 3, 103, 9)),
            geometry().copy(searchArea = AdvancedScreenRect(0, 0, 7, 6)),
        )) {
            assertThrows(IllegalArgumentException::class.java) { resolve(geometry = invalid) }
        }
    }

    @Test
    fun `malformed or too-small overrides never silently become another search area`() {
        val invalid = mutableListOf<Any>(
            JSONObject.NULL, true, "0,0,100,80", JSONObject(),
            region(0, 0, 100, 80).put("extra", 1),
            region(-1, 0, 100, 80), region(0, 0, 101, 80),
            region(0, -1, 100, 80), region(0, 0, 100, 81),
            region(10, 0, 9, 6), region(0, 0, 7, 6), region(0, 0, 8, 5),
            region(0, 0, 100, 80).put("left", Long.MAX_VALUE),
            region(0, 0, 100, 80).put("right", Int.MAX_VALUE.toLong() + 1),
        )
        for (coordinate in listOf(JSONObject.NULL, true, "0", 0.5)) {
            invalid += region(0, 0, 100, 80).put("left", coordinate)
        }
        for (value in invalid) {
            assertThrows(IllegalArgumentException::class.java) { resolve(JSONObject().put("region", value), geometry()) }
        }
        for (decimal in listOf("0.0", "0e0")) {
            val request = JSONObject("""{"region":{"left":$decimal,"top":0,"right":100,"bottom":80}}""")
            assertThrows(IllegalArgumentException::class.java) { resolve(request, geometry()) }
        }
        // Matching an exactly fitting crop is valid, including its exclusive right/bottom edges.
        assertEquals(Rect(92, 74, 100, 80), resolve(JSONObject().put("region", region(92, 74, 100, 80)), geometry()).area)
    }

    private fun geometry(searchArea: AdvancedScreenRect? = null): AdvancedImageGeometry =
        AdvancedImageGeometry(100, 80, AdvancedScreenRect(2, 3, 10, 9), searchArea)

    private fun resolve(arguments: JSONObject = JSONObject(), geometry: AdvancedImageGeometry?): ScreenProofImageSearch =
        resolveScreenProofImageSearch(arguments, geometry, 100, 80, 8, 6, Rect(10, 20, 30, 35))

    private fun region(left: Int, top: Int, right: Int, bottom: Int): JSONObject =
        JSONObject().put("left", left).put("top", top).put("right", right).put("bottom", bottom)
}
