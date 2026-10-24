/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import android.graphics.Point
import android.graphics.Rect
import android.graphics.RectF
import io.github.vibhor1102.macrion.advanced.storage.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedGesturePortabilityTest {
    private val strokes = """[{"path":{"nodes":[{"position":{"x":10,"y":20},"controlOut":{"x":15.25,"y":30}},{"position":{"x":40,"y":50},"controlIn":{"x":35,"y":45.75}}]},"duration":0.5,"start":0.1},{"path":{"nodes":[{"position":{"x":60,"y":70}}]},"duration":0.3,"start":0.2}]"""
    private val resource = AdvancedGestureResource("recorded", "Recorded", strokes, AdvancedGestureGeometry(100, 100))
    private val dimensions = Point(400, 200)
    private val defaults = AdvancedReferenceLayout(100, 100, anchor = "right")

    private fun resolve(args: JSONObject = JSONObject().put("resource", "recorded"), saved: AdvancedGestureResource = resource) =
        resolveAdvancedGesturePayload(args, dimensions, mapOf(saved.id to saved), defaults)

    @Test fun `named curves and fingers map together while physical timing is unchanged`() {
        val payload = resolve()
        val first = payload.getJSONArray("strokes").getJSONObject(0)
        val nodes = first.getJSONObject("path").getJSONArray("nodes")
        assertEquals(220.0, nodes.getJSONObject(0).getJSONObject("position").getDouble("x"), 0.0001)
        assertEquals(40.0, nodes.getJSONObject(0).getJSONObject("position").getDouble("y"), 0.0001)
        assertEquals(230.5, nodes.getJSONObject(0).getJSONObject("controlOut").getDouble("x"), 0.0001)
        assertEquals(91.5, nodes.getJSONObject(1).getJSONObject("controlIn").getDouble("y"), 0.0001)
        val gesture = resolveAdvancedRecordedGesture(payload, Rect(0, 0, 400, 200))
        assertEquals(2, gesture.strokeCount)
        assertEquals(100L, gesture.getStroke(0).startTime)
        assertEquals(500L, gesture.getStroke(0).duration)
        assertEquals(200L, gesture.getStroke(1).startTime)
        assertEquals(300L, gesture.getStroke(1).duration)
        val bounds = RectF()
        gesture.getStroke(0).path.computeBounds(bounds, true)
        assertEquals(220f, bounds.left, 0.0001f)
        assertEquals(280f, bounds.right, 0.0001f)
        assertEquals(strokes, resource.strokes)
    }

    @Test fun `explicit policy and viewport rebase from each recording instead of the macro reference`() {
        val args = JSONObject().put("resource", "recorded").put("layout", layout())
            .put("referenceWidth", 800).put("referenceHeight", 800)
        val point = resolve(args).getJSONArray("strokes").getJSONObject(0).getJSONObject("path")
            .getJSONArray("nodes").getJSONObject(0).getJSONObject("position")
        // Fit a square into the 300 x 100 viewport, anchored to its left.
        assertEquals(50.0, point.getDouble("x"), 0.0001)
        assertEquals(40.0, point.getDouble("y"), 0.0001)
    }

    @Test fun `inline and legacy recordings stay actual unless a layout is explicitly supplied`() {
        val actual = resolve(saved = resource.copy(geometry = null))
        val inline = resolve(JSONObject().put("strokes", actual.getJSONArray("strokes")))
        assertEquals(10.0, position(inline).getDouble("x"), 0.0001)
        val mapped = resolve(JSONObject().put("strokes", actual.getJSONArray("strokes"))
            .put("layout", layout()).put("referenceWidth", 100).put("referenceHeight", 100))
        assertEquals(50.0, position(mapped).getDouble("x"), 0.0001)
        val legacyMapped = resolve(JSONObject().put("resource", "recorded").put("layout", layout())
            .put("referenceWidth", 100).put("referenceHeight", 100), resource.copy(geometry = null))
        assertEquals(50.0, position(legacyMapped).getDouble("x"), 0.0001)
    }

    @Test fun `stale layouts mismatched orientations and later offscreen fingers reject the whole gesture`() {
        val cases = listOf(
            JSONObject().put("resource", "recorded").put("layout", layout().put("deviceWidth", 401))
                .put("referenceWidth", 100).put("referenceHeight", 100),
            JSONObject().put("resource", "recorded").put("strokes", JSONArray()),
            JSONObject().put("resource", "recorded").put("referenceWidth", 100),
            JSONObject().put("resource", "missing"),
        )
        cases.forEach { args -> assertThrows(RuntimeException::class.java) { resolve(args) } }
        assertThrows(IllegalArgumentException::class.java) {
            resolve(saved = resource.copy(geometry = AdvancedGestureGeometry(100, 200)))
        }
        val offscreen = resource.copy(strokes = """[{"path":{"nodes":[{"position":{"x":100,"y":20}}]},"duration":0.5,"start":0},{"path":{"nodes":[{"position":{"x":199,"y":20}}]},"duration":0.5,"start":0}]""",
            geometry = AdvancedGestureGeometry(200, 100))
        assertThrows(IllegalArgumentException::class.java) {
            resolveAdvancedGesturePayload(JSONObject().put("resource", "recorded"), Point(100, 100),
                mapOf(offscreen.id to offscreen), AdvancedReferenceLayout(200, 100))
        }
    }

    @Test fun `screen tools map once and edited reference geometry plays back at the same position`() {
        val displayed = resource.onDisplay(dimensions, defaults)
        val replay = resolve(saved = displayed)
        assertEquals(position(resolve()).toString(), position(replay).toString())
        assertEquals(AdvancedGestureGeometry(400, 200), displayed.geometry)
        assertEquals(AdvancedGestureGeometry(100, 100), resource.geometry)
    }

    private fun position(payload: JSONObject) = payload.getJSONArray("strokes").getJSONObject(0)
        .getJSONObject("path").getJSONArray("nodes").getJSONObject(0).getJSONObject("position")

    private fun layout() = JSONObject().put("policy", "fit").put("anchor", "left")
        .put("deviceWidth", 400).put("deviceHeight", 200)
        .put("viewport", JSONObject().put("left", 40).put("top", 20).put("right", 340).put("bottom", 120))
}
