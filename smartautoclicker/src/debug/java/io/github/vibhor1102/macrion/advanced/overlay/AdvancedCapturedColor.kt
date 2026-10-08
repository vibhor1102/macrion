/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.graphics.Bitmap

/** Average the selected crop's RGB channels, storing each mean as an integer channel. */
internal fun capturedColorRgb(bitmap: Bitmap): Int {
    require(!bitmap.isRecycled) { "The captured color bitmap has already been recycled." }
    require(bitmap.width > 0 && bitmap.height > 0) { "The captured color bitmap must contain pixels." }

    val row = IntArray(bitmap.width)
    var red = 0L
    var green = 0L
    var blue = 0L
    for (y in 0 until bitmap.height) {
        bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
        for (pixel in row) {
            red += (pixel ushr 16) and 0xFF
            green += (pixel ushr 8) and 0xFF
            blue += pixel and 0xFF
        }
    }

    val count = bitmap.width.toLong() * bitmap.height.toLong()
    return ((red / count).toInt() shl 16) or
        ((green / count).toInt() shl 8) or
        (blue / count).toInt()
}
