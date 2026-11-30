/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.base.workarounds

import android.os.Build
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class UnblockGestureSchedulerTests {
    @Test
    fun permitsOnlyOneTriggerPerTenElapsedSeconds() {
        val scheduler = UnblockGestureScheduler()
        assertFalse(scheduler.shouldTrigger())
        ShadowSystemClock.advanceBy(Duration.ofMillis(9_999))
        assertFalse(scheduler.shouldTrigger())
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        assertTrue(scheduler.shouldTrigger())
        assertFalse(scheduler.shouldTrigger())
    }
}
