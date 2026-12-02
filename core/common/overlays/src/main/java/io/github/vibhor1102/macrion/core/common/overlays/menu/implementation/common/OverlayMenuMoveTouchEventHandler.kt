/*
 * Copyright (C) 2023 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.common

import android.graphics.Point
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

internal class OverlayMenuMoveTouchEventHandler(
    private val onMenuMoved: (Point) -> Unit,
) {

    private data class Drag(val initialWindowPosition: Point, val initialTouchPosition: Point)

    private var activeDrag: Drag? = null

    fun onTouchEvent(viewToMove: View, event: MotionEvent): Boolean =
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> startDrag(viewToMove, event)
            MotionEvent.ACTION_MOVE -> move(event)
            MotionEvent.ACTION_UP -> finishDrag(restorePosition = false)
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> finishDrag(restorePosition = true)
            else -> false
        }

    fun reset() {
        activeDrag = null
    }

    private fun startDrag(viewToMove: View, event: MotionEvent): Boolean {
        reset()
        val layoutParams = viewToMove.layoutParams as? WindowManager.LayoutParams ?: return false
        activeDrag = Drag(Point(layoutParams.x, layoutParams.y), Point(event.rawX.toInt(), event.rawY.toInt()))
        viewToMove.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        return true
    }

    private fun move(event: MotionEvent): Boolean {
        val drag = activeDrag ?: return false
        onMenuMoved(
            Point(
                drag.initialWindowPosition.x + (event.rawX.toInt() - drag.initialTouchPosition.x),
                drag.initialWindowPosition.y + (event.rawY.toInt() - drag.initialTouchPosition.y),
            )
        )
        return true
    }

    private fun finishDrag(restorePosition: Boolean): Boolean {
        val drag = activeDrag ?: return false
        reset()
        if (restorePosition) onMenuMoved(drag.initialWindowPosition)
        return true
    }
}
