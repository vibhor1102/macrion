/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.overlays.menu

import android.graphics.Point
import kotlin.math.roundToInt

internal const val MENU_BUTTON_SIZE_DP = 48
internal const val MENU_PADDING_DP = 4
internal const val MENU_BUTTON_COLUMN_WIDTH_DP = MENU_BUTTON_SIZE_DP + 2 * MENU_PADDING_DP

internal fun menuButtonColumnHeightDp(visibleButtons: Int): Int =
    MENU_BUTTON_SIZE_DP * visibleButtons + 2 * MENU_PADDING_DP

internal fun estimatedExpandedMenuSize(measuredWidth: Int, visibleButtons: Int, density: Float): Point =
    Point(
        maxOf(measuredWidth, (MENU_BUTTON_COLUMN_WIDTH_DP * density).roundToInt()),
        (menuButtonColumnHeightDp(visibleButtons.coerceAtLeast(1)) * density).roundToInt(),
    )

internal fun expandedMenuPosition(displaySize: Point, menuSize: Point, savedPosition: Point?): Point =
    clampMenuPosition(
        displaySize, menuSize.x, menuSize.y,
        savedPosition ?: Point((displaySize.x - menuSize.x) / 2, displaySize.y / 2 - menuSize.y),
    )

internal fun clampMenuPosition(displaySize: Point, menuWidth: Int, menuHeight: Int, position: Point): Point =
    Point(
        position.x.coerceIn(0, (displaySize.x - menuWidth).coerceAtLeast(0)),
        position.y.coerceIn(0, (displaySize.y - menuHeight).coerceAtLeast(0)),
    )
