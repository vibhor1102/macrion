/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.overlays.menu

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import io.github.vibhor1102.macrion.core.base.extensions.safeUpdateViewLayout
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.common.OverlayDismissTargetController
import kotlin.math.hypot

/** Handles one touch on the tucked tab, including the drag and optional dismiss target. */
internal class TuckedMenuTouchHandler(
    private val host: ComposeOverlayMenuHost,
    private val layoutParams: WindowManager.LayoutParams,
    private val windowManager: WindowManager,
    private val getGeometry: () -> TuckedMenuGeometry,
    private val createDismissTarget: (() -> OverlayDismissTargetController)?,
    private val onInteraction: () -> Unit,
    private val onDismiss: () -> Unit,
) {
    private class Touch(
        val startX: Float,
        val startY: Float,
        val initialWindowY: Int,
        val initiallyDockedOnLeft: Boolean,
        var dragging: Boolean = false,
        var hoveringDismiss: Boolean = false,
    )

    private val scaledTouchSlop by lazy(LazyThreadSafetyMode.NONE) {
        ViewConfiguration.get(host.context).scaledTouchSlop
    }
    private var activeTouch: Touch? = null
    private var dismissTarget: OverlayDismissTargetController? = null

    fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activeTouch = Touch(event.rawX, event.rawY, layoutParams.y, host.isDockedOnLeft)
                onInteraction()
            }
            MotionEvent.ACTION_MOVE -> move(event)
            MotionEvent.ACTION_UP -> finishTouch()
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                restoreInitialDock()
                activeTouch = null
                dismissTarget?.hide()
            }
            MotionEvent.ACTION_POINTER_UP -> Unit
            else -> return false
        }
        return true
    }

    fun reset() {
        restoreInitialDock()
        activeTouch = null
        dismissTarget?.destroy()
        dismissTarget = null
    }

    private fun move(event: MotionEvent) {
        val touch = activeTouch ?: return
        val dy = event.rawY - touch.startY
        if (!touch.dragging) {
            val dx = event.rawX - touch.startX
            if (hypot(dx, dy) <= scaledTouchSlop) return

            touch.dragging = true
            host.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val target = dismissTarget ?: createDismissTarget?.invoke()?.also { dismissTarget = it }
            target?.show()
        }

        // The target uses ordinary Android dp. Only the toolbar scales with the overlay setting.
        val targetDensity = createDismissTarget?.let { host.resources.displayMetrics.density }
        val position = getGeometry().drag(event.rawX, event.rawY, touch.initialWindowY + dy, targetDensity)
        if (position.hoveringDismiss && !touch.hoveringDismiss) {
            host.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        }
        touch.hoveringDismiss = position.hoveringDismiss
        dismissTarget?.updateHoverState(position.hoveringDismiss)
        host.isDockedOnLeft = position.dockOnLeft
        updatePosition(position.x, position.y)
        onInteraction()
    }

    private fun finishTouch() {
        val touch = activeTouch ?: return
        activeTouch = null
        if (!touch.dragging) {
            host.performClick()
            return
        }

        dismissTarget?.hide()
        if (touch.hoveringDismiss) {
            val haptic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) HapticFeedbackConstants.CONFIRM
                else HapticFeedbackConstants.LONG_PRESS
            host.performHapticFeedback(haptic)
            onDismiss()
        } else {
            updatePosition(getGeometry().dockX(host.isDockedOnLeft), layoutParams.y)
            onInteraction()
        }
    }

    private fun restoreInitialDock() {
        val touch = activeTouch?.takeIf { it.dragging } ?: return
        val geometry = getGeometry()
        host.isDockedOnLeft = touch.initiallyDockedOnLeft
        updatePosition(geometry.dockX(touch.initiallyDockedOnLeft), geometry.dockY(touch.initialWindowY))
    }

    private fun updatePosition(x: Int, y: Int) {
        if (layoutParams.x == x && layoutParams.y == y) return
        layoutParams.x = x
        layoutParams.y = y
        windowManager.safeUpdateViewLayout(host, layoutParams)
    }
}
