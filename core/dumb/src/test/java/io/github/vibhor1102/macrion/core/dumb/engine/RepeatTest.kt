/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.dumb.engine

import io.github.vibhor1102.macrion.core.dumb.domain.model.RepeatableWithDelay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RepeatTest {
    @Test
    fun cancellationStopsAnInfiniteRepeatWhenTheActionDoesNotSuspend() = runTest {
        var executions = 0
        val playback = launch {
            repeatable(infinite = true, count = 1, delayMs = 0).repeat {
                check(++executions == 1)
                cancel()
            }
        }
        playback.join()

        assertTrue(playback.isCancelled)
        assertEquals(1, executions)
    }

    @Test
    fun finiteRepeatKeepsItsConfiguredCountAndDelay() = runTest {
        val startTimes = mutableListOf<Long>()
        repeatable(infinite = false, count = 3, delayMs = 10).repeat { startTimes += currentTime }

        assertEquals(listOf(0L, 10L, 20L), startTimes)
        assertEquals(30L, currentTime)
    }

    private fun repeatable(infinite: Boolean, count: Int, delayMs: Long) = object : RepeatableWithDelay {
        override val isRepeatInfinite = infinite
        override val repeatCount = count
        override val repeatDelayMs = delayMs
    }
}
