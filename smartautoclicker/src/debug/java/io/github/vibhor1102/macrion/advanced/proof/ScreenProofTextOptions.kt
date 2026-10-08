/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Rect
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
): ScreenProofTextSearch {
    validateAdvancedTextTarget(target)
    require(target.frameWidth == frameWidth && target.frameHeight == frameHeight) {
        "The text target uses a different display size; select its region again."
    }
    val area = if (arguments.has("region")) screenProofTextRegion(arguments.get("region")) else {
        target.area?.let { Rect(it.left, it.top, it.right, it.bottom) } ?: Rect(0, 0, frameWidth, frameHeight)
    }
    require(area.left >= 0 && area.top >= 0 && area.right <= frameWidth && area.bottom <= frameHeight &&
        area.left < area.right && area.top < area.bottom
    ) { "A text region must be a positive rectangle inside the captured display." }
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

private fun screenProofTextRegion(value: Any): Rect {
    val region = value as? JSONObject ?: throw IllegalArgumentException("A text region must be an object.")
    require(region.keys().asSequence().toSet() == setOf("left", "top", "right", "bottom")) {
        "A text region needs exactly left, top, right and bottom."
    }
    fun coordinate(key: String): Int {
        val raw = region.get(key)
        require(raw is Int || raw is Long) { "Text region coordinates must be whole numbers." }
        val number = (raw as Number).toLong()
        require(number in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
            "Text region coordinates are outside the supported range."
        }
        return number.toInt()
    }
    return Rect(coordinate("left"), coordinate("top"), coordinate("right"), coordinate("bottom"))
}
