/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedColorTarget
import org.json.JSONObject

/** The native matcher compares the average RGB of this exact screen region. */
internal data class ScreenProofColorSearch(val color: Int, val area: Rect, val threshold: Int)

internal fun resolveScreenProofColorSearch(
    arguments: JSONObject,
    target: AdvancedColorTarget,
    frameWidth: Int,
    frameHeight: Int,
): ScreenProofColorSearch {
    validateAdvancedColorTarget(target)
    require(target.frameWidth == frameWidth && target.frameHeight == frameHeight) {
        "The color target was captured at a different display size; capture it again."
    }
    val area = if (arguments.has("region")) screenProofColorRegion(arguments.get("region")) else {
        target.area.let { Rect(it.left, it.top, it.right, it.bottom) }
    }
    require(area.left >= 0 && area.top >= 0 && area.right <= frameWidth && area.bottom <= frameHeight &&
        area.left < area.right && area.top < area.bottom
    ) { "A color region must be a positive rectangle inside the captured display." }
    val threshold = if (!arguments.has("threshold")) target.threshold.toLong() else {
        val value = arguments.get("threshold")
        require(value is Int || value is Long) { "A color threshold must be a whole number." }
        (value as Number).toLong()
    }
    require(threshold in AdvancedColorTarget.MIN_THRESHOLD.toLong()..AdvancedColorTarget.MAX_THRESHOLD.toLong()) {
        "A color threshold must be from ${AdvancedColorTarget.MIN_THRESHOLD} to ${AdvancedColorTarget.MAX_THRESHOLD} percent."
    }
    return ScreenProofColorSearch(target.rgb or 0xFF000000.toInt(), area, threshold.toInt())
}

private fun screenProofColorRegion(value: Any): Rect {
    val region = value as? JSONObject ?: throw IllegalArgumentException("A color region must be an object.")
    require(region.keys().asSequence().toSet() == setOf("left", "top", "right", "bottom")) {
        "A color region needs exactly left, top, right and bottom."
    }
    fun coordinate(key: String): Int {
        val raw = region.get(key)
        require(raw is Int || raw is Long) { "Color region coordinates must be whole numbers." }
        val number = (raw as Number).toLong()
        require(number in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
            "Color region coordinates are outside the supported range."
        }
        return number.toInt()
    }
    return Rect(coordinate("left"), coordinate("top"), coordinate("right"), coordinate("bottom"))
}
