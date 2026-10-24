/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedReferenceLayout
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedColorTarget
import org.json.JSONObject

/** The native matcher compares average RGB in this resolved actual-pixel region. */
internal data class ScreenProofColorSearch(val color: Int, val area: Rect, val threshold: Int)

internal fun resolveScreenProofColorSearch(
    arguments: JSONObject,
    target: AdvancedColorTarget,
    frameWidth: Int,
    frameHeight: Int,
    defaults: AdvancedReferenceLayout? = null,
): ScreenProofColorSearch {
    validateAdvancedColorTarget(target)
    val layout = resolveScreenLayout(arguments, frameWidth, frameHeight, defaults)
    val area = if (arguments.has("region")) actualScreenRegion(arguments.get("region"), frameWidth, frameHeight)
        else layout.region(target.area.let { Rect(it.left, it.top, it.right, it.bottom) }, target.frameWidth, target.frameHeight)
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
