/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.core.common.overlays.menu

import android.annotation.SuppressLint
import android.content.Context
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.DrawableRes
import androidx.annotation.IdRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dagger.hilt.EntryPoints
import io.github.vibhor1102.macrion.core.common.overlays.di.OverlaysEntryPoint

/** Stable native interaction/tutorial anchor; Compose owns the visual icon and placement. */
@SuppressLint("ViewConstructor")
class OverlayMenuButtonView(context: Context, icon: Int) : FrameLayout(context) {
    private var iconResource by mutableIntStateOf(icon)
    internal var composeVisibility by mutableIntStateOf(View.VISIBLE)
        private set
    internal var composeAlpha by mutableFloatStateOf(1f)
        private set

    fun setImageResource(@DrawableRes resource: Int) { iconResource = resource }

    internal val currentIconResource: Int get() = iconResource

    override fun setVisibility(visibility: Int) {
        super.setVisibility(visibility)
        composeVisibility = visibility
    }

    override fun setAlpha(alpha: Float) {
        super.setAlpha(alpha)
        composeAlpha = alpha
    }

    // Keep one owner for the whole pointer sequence, including native tutorial monitoring.
    override fun onInterceptTouchEvent(event: MotionEvent) = true
}

/**
 * Non-rendering compatibility anchor for a Compose content panel.
 */
@SuppressLint("ViewConstructor")
class OverlayMenuContentAnchor(
    context: Context,
    initiallyVisible: Boolean = true,
) : View(context) {

    var composeVisibility by mutableIntStateOf(
        if (initiallyVisible) View.VISIBLE else View.GONE,
    )
        private set

    init {
        super.setVisibility(if (initiallyVisible) View.VISIBLE else View.GONE)
    }

    override fun setVisibility(visibility: Int) {
        super.setVisibility(visibility)
        composeVisibility = visibility
    }
}

/** WindowManager needs a View root. Lookups must work before composition attaches. */
class ComposeOverlayMenuHost(context: Context) : FrameLayout(context) {
    internal var gestureInteractionGuard = try {
        EntryPoints.get(context.applicationContext, OverlaysEntryPoint::class.java).gestureInteractionGuard()
    } catch (_: IllegalStateException) {
        null // Plain contexts used by overlay previews and tests have no application component.
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val physicalTouch = event.deviceId >= 0 && event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)
        if (physicalTouch && event.actionMasked == MotionEvent.ACTION_DOWN) {
            gestureInteractionGuard?.onTouchStarted(this)
        }
        return try {
            super.dispatchTouchEvent(event)
        } finally {
            if (physicalTouch && (event.actionMasked == MotionEvent.ACTION_UP ||
                    event.actionMasked == MotionEvent.ACTION_CANCEL)) {
                // Finish after click handlers, so Pause/Stop cancel execution before the gate opens.
                gestureInteractionGuard?.onTouchFinished(this)
            }
        }
    }

    override fun onDetachedFromWindow() {
        gestureInteractionGuard?.onTouchFinished(this)
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (visibility != View.VISIBLE) gestureInteractionGuard?.onTouchFinished(this)
        super.onWindowVisibilityChanged(visibility)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        if (visibility != View.VISIBLE) gestureInteractionGuard?.onTouchFinished(this)
        super.onVisibilityChanged(changedView, visibility)
    }

    internal val anchors = mutableMapOf<Int, View>()
    internal val buttons = mutableListOf<OverlayMenuButtonView>()
    internal var isTucked by mutableStateOf(false)
    internal var isDockedOnLeft by mutableStateOf(true)
    internal var onUntuckRequested: (() -> Unit)? = null
    internal var onTuckedTouch: ((MotionEvent) -> Boolean)? = null

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (isTucked) return true
        return super.onInterceptTouchEvent(ev)
    }

    @SuppressLint("ClickableViewAccessibility") // The tucked-touch callback dispatches taps through performClick().
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isTucked) {
            return onTuckedTouch?.invoke(event) ?: false
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        if (!isTucked) return super.performClick()
        super.performClick()
        onUntuckRequested?.invoke()
        return true
    }
}

@Suppress("UNCHECKED_CAST")
fun <T : View> ComposeOverlayMenuHost.findOverlayView(@IdRes id: Int): T =
    (anchors[id] ?: findViewById<View>(id)
        ?: error("Missing overlay anchor $id")) as T
