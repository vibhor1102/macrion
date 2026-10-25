/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Point
import android.graphics.Rect
import io.github.vibhor1102.macrion.core.base.gesture.SwipePoint
import io.github.vibhor1102.macrion.core.common.actions.gesture.TouchWaypoint
import io.github.vibhor1102.macrion.core.common.actions.gesture.TimedSwipePlan
import io.github.vibhor1102.macrion.core.common.actions.gesture.planTimedSwipe
import org.json.JSONArray
import org.json.JSONObject

/** Untrusted worker values are detached/validated before taking the physical input lane. */
internal fun resolveAdvancedTimedSwipe(args: JSONObject, display: Point, bounds: Rect): TimedSwipePlan {
    require(args.keys().asSequence().toSet() == setOf("paths")) { "A waypoint gesture requires only paths" }
    val rawPaths = args.get("paths") as? JSONArray ?: error("Finger paths must be a list")
    require(rawPaths.length() in 1..10) { "Invalid finger count" }
    val paths = (0 until rawPaths.length()).map { finger ->
        val path = rawPaths.get(finger) as? JSONArray ?: error("A finger path must be a list")
        require(path.length() in 2..256) { "Invalid waypoint count" }
        (0 until path.length()).map { index ->
            val point = path.get(index) as? JSONObject ?: error("A waypoint must be an object")
            require(point.keys().asSequence().toSet() == setOf("x", "y", "holdMs", "speed")) { "Invalid waypoint fields" }
            fun number(key: String): Double {
                val value = point.get(key)
                require(value is Number && value.toDouble().isFinite()) { "$key must be finite" }
                return value.toDouble()
            }
            val x = number("x").toFloat(); val y = number("y").toFloat()
            require(x.isFinite() && y.isFinite() && x >= bounds.left && y >= bounds.top && x < bounds.right && y < bounds.bottom) {
                "Waypoint is outside the display"
            }
            val hold = point.get("holdMs")
            require(hold is Int || hold is Long) { "Waypoint holds require whole milliseconds" }
            TouchWaypoint(SwipePoint(x, y), (hold as Number).toLong(), number("speed"))
        }
    }
    return planTimedSwipe(paths, minOf(display.x, display.y).toDouble() / 720)
}
