/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.accessibilityservice.GestureDescription
import android.graphics.Rect
import io.github.vibhor1102.macrion.core.base.gesture.SwipePath
import kotlinx.serialization.json.Json
import org.json.JSONObject

/** Recorded geometry uses the same path model and controls as Smart's gesture editor. */
internal fun resolveAdvancedRecordedGesture(arguments: JSONObject, bounds: Rect): GestureDescription {
    require(arguments.keys().asSequence().toSet() == setOf("strokes")) { "A gesture requires only strokes" }
    val strokes = arguments.getJSONArray("strokes")
    require(strokes.length() in 1..GestureDescription.getMaxStrokeCount()) { "Invalid stroke count" }
    val builder = GestureDescription.Builder()
    var nodes = 0
    repeat(strokes.length()) { index ->
        val stroke = strokes.getJSONObject(index)
        require(stroke.keys().asSequence().toSet() == setOf("path", "durationMs", "startMs")) { "Invalid stroke fields" }
        fun timing(key: String): Long {
            val value = stroke.get(key)
            require(value is Int || value is Long) { "Stroke timing must use whole milliseconds" }
            return (value as Number).toLong()
        }
        val duration = timing("durationMs")
        val start = timing("startMs")
        require(duration in 1..60_000 && start >= 0 && start <= 60_000 - duration) { "Invalid stroke timing" }
        val path = Json.decodeFromString<SwipePath>(stroke.getJSONObject("path").toString())
        nodes += path.nodes.size
        require(nodes <= 1024 && path.nodes.size in 1..256) { "Recorded path is too large" }
        require(path.nodes.size == 1 || path.isValid()) { "Invalid recorded path" }
        path.nodes.forEach { node ->
            listOfNotNull(node.position, node.controlIn, node.controlOut).forEach { point ->
                require(point.x.isFinite() && point.y.isFinite() && point.x >= bounds.left && point.y >= bounds.top &&
                    point.x < bounds.right && point.y < bounds.bottom) { "Recorded gesture is outside the display" }
            }
        }
        builder.addStroke(GestureDescription.StrokeDescription(path.toAndroidPath(), start, duration))
    }
    return builder.build()
}
