/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.graphics.Bitmap
import android.graphics.Color

/** Opaque native-size patterns for the controlled Ready, Held, and Done gesture states. */
internal fun generalGestureProofPattern(size: Int, stage: Int): Bitmap {
    require(size > 0) { "Pattern size must be positive" }
    require(stage in 0..2) { "Unknown gesture proof stage" }

    val colors = when (stage) {
        0 -> intArrayOf(Color.rgb(230, 25, 70), Color.rgb(30, 220, 80), Color.rgb(25, 70, 230), Color.WHITE)
        1 -> intArrayOf(Color.rgb(245, 150, 20), Color.rgb(155, 35, 230), Color.rgb(20, 225, 235), Color.BLACK)
        else -> intArrayOf(Color.rgb(175, 235, 20), Color.rgb(240, 30, 205), Color.rgb(15, 40, 100), Color.rgb(180, 185, 195))
    }
    val pixels = IntArray(Math.multiplyExact(size, size)) { offset ->
        val row = (offset / size).toLong() * 8 / size
        val column = (offset % size).toLong() * 8 / size
        val index = when (stage) {
            0 -> row * 3 + column + row * column % 3
            1 -> row + column * 3 + (row + column) * (row + column) % 5
            else -> row * 5 + column * 7 + (row * column + column) % 7
        }
        colors[(index % colors.size).toInt()]
    }
    return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
}
