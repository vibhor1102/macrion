/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder

import org.junit.Assert.assertEquals
import org.junit.Test

class DurationRecorderTests {
    @Test
    fun usesProcessingTimestampsAndStartsFreshAfterReset() {
        val recorder = DurationRecorder()
        assertEquals(0L, recorder.durationMs(0L))
        recorder.start(10L)
        assertEquals(250L, recorder.durationMs(260L))

        recorder.reset()
        assertEquals(0L, recorder.durationMs(360L))
        recorder.start(360L)
        assertEquals(75L, recorder.durationMs(435L))
    }
}
