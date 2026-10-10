/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof
import android.app.Application
import android.graphics.Rect
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AdvancedRecordedGestureTest {
    @Test fun `parallel fingers keep their individual duration and delayed start`() {
        val args = JSONObject().put("strokes", JSONArray().put(stroke(10, 20, 500, 100)).put(stroke(30, 40, 300, 200)))
        val gesture = resolveAdvancedRecordedGesture(args, Rect(0, 0, 100, 100))
        assertEquals(2, gesture.strokeCount)
        assertEquals(100L, gesture.getStroke(0).startTime)
        assertEquals(500L, gesture.getStroke(0).duration)
        assertEquals(200L, gesture.getStroke(1).startTime)
        assertEquals(300L, gesture.getStroke(1).duration)
    }
    @Test fun `out of bounds and excessive total duration fail before Android dispatch`() {
        val bounds = Rect(0, 0, 100, 100)
        for (value in listOf(stroke(100, 20, 500, 0), stroke(20, 20, 60000, 1), stroke(20, 20, 0, 0))) {
            assertThrows(IllegalArgumentException::class.java) { resolveAdvancedRecordedGesture(JSONObject().put("strokes", JSONArray().put(value)), bounds) }
        }
    }
    private fun stroke(x: Int, y: Int, duration: Long, start: Long) = JSONObject()
        .put("path", JSONObject().put("nodes", JSONArray().put(JSONObject().put("position", JSONObject().put("x", x).put("y", y)))))
        .put("durationMs", duration).put("startMs", start)
}
