/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.graphics.Bitmap
import android.graphics.Point
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect

internal const val COLOR_SCREEN_PROOF_RED_RGB = 0xEE3344
internal const val COLOR_SCREEN_PROOF_GREEN_RGB = 0x33DD77

/** Small native-pixel sample well inside the fixture's uniform color band. */
internal fun colorScreenProofRegion(dimensions: Point): AdvancedScreenRect {
    require(dimensions.x > 0 && dimensions.y > 0) { "Display dimensions must be positive" }
    val width = minOf(64, dimensions.x)
    val height = minOf(64, (dimensions.y / 4).coerceAtLeast(1))
    val centerX = dimensions.x / 2
    val centerY = (dimensions.y.toLong() * 5 / 8).toInt()
    val left = (centerX - width / 2).coerceIn(0, dimensions.x - width)
    val top = (centerY - height / 2).coerceIn(0, dimensions.y - height)
    return AdvancedScreenRect(left, top, left + width, top + height)
}

/** The same opaque native-size image patterns used by the gesture proof. */
internal fun colorScreenProofPattern(size: Int, done: Boolean): Bitmap =
    generalGestureProofPattern(size, if (done) 2 else 0)
