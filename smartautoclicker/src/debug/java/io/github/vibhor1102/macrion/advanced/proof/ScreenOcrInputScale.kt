/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import kotlin.math.floor
import org.json.JSONObject

/** Match native ocrInputSize before acquiring pixels or loading models. */
internal fun resolveScreenOcrInputScale(arguments: JSONObject, width: Int, height: Int): Double {
    val value = if (arguments.has("scale")) arguments.get("scale") else 1.0
    require(value is Number && value.toDouble().isFinite() && value.toDouble() > 0) {
        "OCR scale must be positive and finite"
    }
    require(width > 0 && height > 0) { "OCR needs a positive search region" }
    val scale = value.toDouble()
    val scaledWidth = floor(width * scale + .5)
    val scaledHeight = floor(height * scale + .5)
    val budget = maxOf(4L * 1024 * 1024, width.toLong() * height).toDouble()
    require(scaledWidth.isFinite() && scaledHeight.isFinite() && scaledWidth >= 1 && scaledHeight >= 1 &&
        scaledWidth <= Int.MAX_VALUE && scaledHeight <= Int.MAX_VALUE && scaledWidth * scaledHeight <= budget) {
        "The scaled OCR region exceeds its processing pixel budget"
    }
    return scale
}
