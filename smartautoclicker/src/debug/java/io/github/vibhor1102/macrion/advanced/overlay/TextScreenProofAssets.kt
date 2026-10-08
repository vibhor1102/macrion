/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.graphics.Bitmap
import android.graphics.Point
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect

internal const val TEXT_SCREEN_PROOF_READY_TEXT = "START ROUND"
internal const val TEXT_SCREEN_PROOF_DONE_TEXT = "ROUND OVER"

/** Exact native-pixel text panel shared by rendering, touch handling, and the OCR target. */
internal fun textScreenProofRegion(dimensions: Point): AdvancedScreenRect {
    require(dimensions.x > 0 && dimensions.y > 0) { "Display dimensions must be positive" }
    val width = (dimensions.x.toLong() * 85 / 100).toInt().coerceAtLeast(1)
    val height = (dimensions.y / 10).coerceAtLeast(1)
    val centerX = dimensions.x / 2
    val centerY = (dimensions.y.toLong() * 7 / 16).toInt()
    val left = (centerX - width / 2).coerceIn(0, dimensions.x - width)
    val top = (centerY - height / 2).coerceIn(0, dimensions.y - height)
    return AdvancedScreenRect(left, top, left + width, top + height)
}

internal fun textScreenProofPattern(size: Int, done: Boolean): Bitmap =
    colorScreenProofPattern(size, done)
