/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedReferenceLayout
import io.github.vibhor1102.macrion.advanced.storage.AdvancedTextTarget
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedTextTarget
import org.json.JSONObject

/** The inherited OCR matcher finds a text block with sufficient substring similarity in this region. */
internal data class ScreenProofTextSearch(
    val text: String,
    val recognitionModelId: String,
    val area: Rect,
    val minSimilarity: Int,
)

internal fun resolveScreenProofTextSearch(
    arguments: JSONObject,
    target: AdvancedTextTarget,
    frameWidth: Int,
    frameHeight: Int,
    defaults: AdvancedReferenceLayout? = null,
): ScreenProofTextSearch {
    validateAdvancedTextTarget(target)
    val layout = resolveScreenLayout(arguments, frameWidth, frameHeight, defaults)
    val area = if (arguments.has("region")) actualScreenRegion(arguments.get("region"), frameWidth, frameHeight)
        else layout.region(target.area?.let { Rect(it.left, it.top, it.right, it.bottom) }, target.frameWidth, target.frameHeight)
    val minimum = if (!arguments.has("min_similarity")) target.minSimilarity.toLong() else {
        val value = arguments.get("min_similarity")
        require(value is Int || value is Long) { "Minimum text similarity must be a whole number." }
        (value as Number).toLong()
    }
    require(minimum in AdvancedTextTarget.MIN_SIMILARITY.toLong()..AdvancedTextTarget.MAX_SIMILARITY.toLong()) {
        "Minimum text similarity must be from ${AdvancedTextTarget.MIN_SIMILARITY} to ${AdvancedTextTarget.MAX_SIMILARITY} percent."
    }
    return ScreenProofTextSearch(target.text, target.alphabet.name, area, minimum.toInt())
}
