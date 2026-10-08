/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.accessibilityservice.GestureDescription
import android.graphics.Rect
import org.json.JSONObject

/** Fully checked physical display coordinates before taking the shared Android gesture lane. */
internal data class ScreenProofGestureOptions(
    val startX: Int,
    val startY: Int,
    val endX: Int,
    val endY: Int,
    val durationMs: Long,
    val isSwipe: Boolean,
)

internal fun resolveScreenProofGestureOptions(
    operation: String,
    arguments: JSONObject,
    bounds: Rect,
    maxDurationMs: Long = GestureDescription.getMaxGestureDuration(),
): ScreenProofGestureOptions {
    val isSwipe = when (operation) {
        "tap" -> false
        "swipe" -> true
        else -> throw IllegalArgumentException("Unsupported gesture operation: $operation")
    }
    val requiredKeys = if (isSwipe) setOf("startX", "startY", "endX", "endY") else setOf("x", "y")
    val keys = arguments.keys().asSequence().toSet()
    require(keys.containsAll(requiredKeys) && keys.all { it in requiredKeys || it == "durationMs" }) {
        "A $operation needs exactly its coordinates and an optional durationMs."
    }
    fun coordinate(key: String): Int {
        val raw = arguments.get(key) as? Number
            ?: throw IllegalArgumentException("$key must be an integer coordinate.")
        val number = raw.toDouble()
        require(number.isFinite() && number >= Int.MIN_VALUE && number <= Int.MAX_VALUE && number % 1.0 == 0.0) {
            "$key must be an integer coordinate."
        }
        return number.toInt()
    }
    val startX = coordinate(if (isSwipe) "startX" else "x")
    val startY = coordinate(if (isSwipe) "startY" else "y")
    val endX = if (isSwipe) coordinate("endX") else startX
    val endY = if (isSwipe) coordinate("endY") else startY
    val durationMs = if (arguments.has("durationMs")) {
        val value = arguments.get("durationMs")
        require(value is Int || value is Long) { "Gesture durationMs must be a whole number." }
        (value as Number).toLong()
    } else if (isSwipe) DEFAULT_SWIPE_DURATION_MS else DEFAULT_TAP_DURATION_MS
    require(durationMs in 1L..maxDurationMs) {
        "Gesture durationMs must be from 1 to $maxDurationMs milliseconds."
    }
    require(!bounds.isEmpty && bounds.contains(startX, startY) && bounds.contains(endX, endY)) {
        "The $operation is outside the permitted display area."
    }
    require(!isSwipe || startX != endX || startY != endY) {
        "A swipe needs different start and end coordinates; use a tap for a stationary press."
    }
    return ScreenProofGestureOptions(startX, startY, endX, endY, durationMs, isSwipe)
}

private const val DEFAULT_TAP_DURATION_MS = 80L
private const val DEFAULT_SWIPE_DURATION_MS = 300L
