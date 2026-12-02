/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.common

import android.content.Context
import android.graphics.Point
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class OverlayMenuMoveTouchEventHandlerTest {
    private val view = View(ApplicationProvider.getApplicationContext<Context>()).apply {
        layoutParams = WindowManager.LayoutParams().apply { x = 100; y = 200 }
    }
    private val positions = mutableListOf<Point>()
    private val handler = OverlayMenuMoveTouchEventHandler { positions += it }

    @Test
    fun movementRequiresADownAndEndsAtRelease() {
        assertFalse(send(MotionEvent.ACTION_MOVE, 20f, 30f))
        assertTrue(send(MotionEvent.ACTION_DOWN, 20f, 30f))
        assertTrue(send(MotionEvent.ACTION_MOVE, 35f, 52f))
        assertTrue(send(MotionEvent.ACTION_UP, 35f, 52f))
        assertFalse(send(MotionEvent.ACTION_MOVE, 60f, 80f))

        assertEquals(listOf(Point(115, 222)), positions)
    }

    @Test
    fun aSecondFingerRestoresTheStartingPositionAndEndsTheDrag() {
        send(MotionEvent.ACTION_DOWN, 20f, 30f)
        send(MotionEvent.ACTION_MOVE, 35f, 52f)
        assertTrue(send(MotionEvent.ACTION_POINTER_DOWN, 40f, 60f))
        assertFalse(send(MotionEvent.ACTION_MOVE, 60f, 80f))

        assertEquals(listOf(Point(115, 222), Point(100, 200)), positions)
    }

    @Test
    fun resettingForAWindowChangeDiscardsPendingMoves() {
        send(MotionEvent.ACTION_DOWN, 20f, 30f)
        handler.reset()
        assertFalse(send(MotionEvent.ACTION_MOVE, 60f, 80f))
        assertTrue(positions.isEmpty())
    }

    private fun send(action: Int, x: Float, y: Float): Boolean {
        val event = MotionEvent.obtain(0L, 10L, action, x, y, 0)
        return try {
            handler.onTouchEvent(view, event)
        } finally {
            event.recycle()
        }
    }
}
