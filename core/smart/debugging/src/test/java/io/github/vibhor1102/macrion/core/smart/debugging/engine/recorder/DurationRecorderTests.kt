/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class DurationRecorderTests {
    @Test
    fun reportsElapsedTimeAndStartsFreshAfterReset() {
        val recorder = DurationRecorder()
        assertEquals(0L, recorder.durationMs())
        recorder.start()
        ShadowSystemClock.advanceBy(Duration.ofMillis(250))
        assertEquals(250L, recorder.durationMs())

        recorder.reset()
        ShadowSystemClock.advanceBy(Duration.ofMillis(100))
        assertEquals(0L, recorder.durationMs())
        recorder.start()
        ShadowSystemClock.advanceBy(Duration.ofMillis(75))
        assertEquals(75L, recorder.durationMs())
    }
}
