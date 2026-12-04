/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.overlays.menu

import android.content.Context
import android.graphics.Point
import android.os.Build
import android.view.MotionEvent
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.common.OverlayDismissTargetController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q], qualifiers = "mdpi")
class TuckedMenuTouchHandlerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val layoutParams = WindowManager.LayoutParams().apply { y = 100 }
    private val displaySize = Point(800, 600)
    private val dismissTarget = mock(OverlayDismissTargetController::class.java)
    private var dismissed = false
    private var clicked = false
    private val host = ComposeOverlayMenuHost(context).apply {
        isTucked = true
        isDockedOnLeft = true
        onUntuckRequested = { clicked = true }
    }
    private val handler = TuckedMenuTouchHandler(
        host = host,
        layoutParams = layoutParams,
        windowManager = mock(WindowManager::class.java),
        getGeometry = { TuckedMenuGeometry(displaySize, density = 2f) },
        createDismissTarget = { dismissTarget },
        onInteraction = {},
        onDismiss = { dismissed = true },
    )

    @Test
    fun scaledToolbarDismissesAtTheUnscaledTargetsCenter() {
        touch(MotionEvent.ACTION_DOWN, 10f, 100f)
        touch(MotionEvent.ACTION_MOVE, 400f, 530f)
        assertEquals(376, layoutParams.x)
        assertEquals(474, layoutParams.y)
        verify(dismissTarget).updateHoverState(true)

        touch(MotionEvent.ACTION_UP, 400f, 530f)
        assertTrue(dismissed)
        assertFalse(clicked)
    }

    @Test
    fun secondFingerRestoresTheStartingDockDuringADrag() {
        touch(MotionEvent.ACTION_DOWN, 10f, 100f)
        touch(MotionEvent.ACTION_MOVE, 700f, 250f)
        assertFalse(host.isDockedOnLeft)
        assertEquals(752, layoutParams.x)
        assertEquals(250, layoutParams.y)

        touch(MotionEvent.ACTION_POINTER_DOWN, 700f, 250f)
        touch(MotionEvent.ACTION_UP, 700f, 250f)
        assertTrue(host.isDockedOnLeft)
        assertEquals(0, layoutParams.x)
        assertEquals(100, layoutParams.y)
        assertFalse(dismissed)
        assertFalse(clicked)
        verify(dismissTarget).hide()
    }

    @Test
    fun displayResizeCancelsTheDragAndRestoresTheOriginalDockWithinTheNewBounds() {
        touch(MotionEvent.ACTION_DOWN, 10f, 100f)
        touch(MotionEvent.ACTION_MOVE, 700f, 250f)
        assertFalse(host.isDockedOnLeft)

        displaySize.set(500, 160)
        handler.reset()
        touch(MotionEvent.ACTION_UP, 700f, 250f)

        assertTrue(host.isDockedOnLeft)
        assertEquals(0, layoutParams.x)
        assertEquals(48, layoutParams.y)
        assertFalse(dismissed)
        assertFalse(clicked)
        verify(dismissTarget).destroy()
    }

    private fun touch(action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(0L, 10L, action, x, y, 0)
        try {
            assertTrue(handler.onTouchEvent(event))
        } finally {
            event.recycle()
        }
    }
}
