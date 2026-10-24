/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.display.config

/** Reported display metadata, independent of any app's content viewport or screenshot. */
data class DisplayInfo(
    val widthPx: Int,
    val heightPx: Int,
    val rotationDegrees: Int,
    val densityDpi: Int,
    val cutoutInsets: DisplayInsets?,
) {
    init {
        require(widthPx > 0 && heightPx > 0 && densityDpi > 0)
        require(rotationDegrees in setOf(0, 90, 180, 270))
        cutoutInsets?.let {
            require(it.left <= widthPx && it.right <= widthPx && it.top <= heightPx && it.bottom <= heightPx)
        }
    }
}

/** Actual display pixels. Null metadata means unavailable; zero insets mean a reported absence of cutouts. */
data class DisplayInsets(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    init { require(left >= 0 && top >= 0 && right >= 0 && bottom >= 0) }
}
