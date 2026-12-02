/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.core.common.overlays.menu

import android.graphics.Point
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.common.OverlayDismissTargetController
import kotlin.math.hypot
import kotlin.math.roundToInt

internal const val TUCKED_TAB_WIDTH_DP = 24
internal const val TUCKED_TAB_HEIGHT_DP = 56

internal class TuckedMenuGeometry(private val displaySize: Point, private val density: Float) {
    private val tabWidth = (TUCKED_TAB_WIDTH_DP * density).roundToInt()
    private val tabHeight = (TUCKED_TAB_HEIGHT_DP * density).roundToInt()
    private val maxTabX = (displaySize.x - tabWidth).coerceAtLeast(0)
    private val maxTabY = (displaySize.y - tabHeight).coerceAtLeast(0)

    fun dockX(onLeft: Boolean): Int = if (onLeft) 0 else maxTabX

    fun dockY(y: Int): Int = y.coerceIn(0, maxTabY)

    fun drag(rawX: Float, rawY: Float, y: Float, dismissTargetDensity: Float?): DragPosition {
        val dockOnLeft = rawX < displaySize.x / 2
        val edgeX = dockX(dockOnLeft)
        val dockedY = y.coerceIn(0f, maxTabY.toFloat())
        val docked = DragPosition(edgeX, dockedY.roundToInt(), dockOnLeft, false)
        if (dismissTargetDensity == null) return docked

        val target = OverlayDismissTargetController.getTargetCenter(displaySize, dismissTargetDensity)
        val distance = hypot(rawX - target.x, rawY - target.y)
        val attractionRadius = OverlayDismissTargetController.ATTRACTION_RADIUS_DP * dismissTargetDensity
        val dismissRadius = OverlayDismissTargetController.DISMISS_RADIUS_DP * dismissTargetDensity
        if (distance >= attractionRadius) return docked

        val ratio = ((attractionRadius - distance) / (attractionRadius - dismissRadius)).coerceIn(0f, 1f)
        val pull = ratio * ratio * (3f - 2f * ratio)
        val targetX = target.x - tabWidth / 2f
        val targetY = target.y - tabHeight / 2f
        return DragPosition(
            x = (edgeX + (targetX - edgeX) * pull).roundToInt().coerceIn(0, maxTabX),
            y = dockY((dockedY + (targetY - dockedY) * pull).roundToInt()),
            dockOnLeft = dockOnLeft,
            hoveringDismiss = distance <= dismissRadius,
        )
    }

    data class DragPosition(val x: Int, val y: Int, val dockOnLeft: Boolean, val hoveringDismiss: Boolean)
}
