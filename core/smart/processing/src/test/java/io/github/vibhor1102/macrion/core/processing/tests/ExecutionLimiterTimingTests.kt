/*
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.core.processing.tests

import io.github.vibhor1102.macrion.core.processing.data.delayProcessingLoop
import io.github.vibhor1102.macrion.core.processing.data.executionIntervalNs
import io.github.vibhor1102.macrion.core.processing.data.remainingLoopDelayMs
import io.github.vibhor1102.macrion.core.processing.domain.DebugReportTimingListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions

class ExecutionLimiterTimingTests {

    @Test
    fun `fractional intervals round up to the next possible wake time`() {
        val interval = checkNotNull(executionIntervalNs(120.0))
        assertEquals(8_333_334L, interval)
        assertEquals(9L, remainingLoopDelayMs(interval, 300_000L))
        assertEquals(8L, remainingLoopDelayMs(interval, 333_334L))
        assertEquals(0L, remainingLoopDelayMs(interval, interval))
    }

    @Test
    fun `fractional rates and invalid saved limits produce defined intervals`() {
        assertEquals(2_000_000_000L, checkNotNull(executionIntervalNs(0.5)))
        assertEquals(Long.MAX_VALUE, checkNotNull(executionIntervalNs(Double.MIN_VALUE)))
        listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY).forEach { rate ->
            assertNull(executionIntervalNs(rate))
        }
    }

    @Test
    fun `unlimited mode safety delay is not reported as limiter time`() = runTest {
        val listener = mock<DebugReportTimingListener>()
        var delayedMs = 0L

        delayProcessingLoop(
            delayMs = 1L,
            timingListener = listener,
            isExecutionLimiterEnabled = false,
            elapsedRealtimeNanos = { error("Clock must not be read") },
            delayBlock = { delayedMs = it },
        )

        assertEquals(1L, delayedMs)
        verifyNoInteractions(listener)
    }

    @Test
    fun `limiter records elapsed wait including partial wait on cancellation`() = runTest {
        val listener = mock<DebugReportTimingListener>()
        val timestamps = ArrayDeque(listOf(100L, 275L))

        try {
            delayProcessingLoop(
                delayMs = 10L,
                timingListener = listener,
                isExecutionLimiterEnabled = true,
                elapsedRealtimeNanos = { timestamps.removeFirst() },
                delayBlock = { throw CancellationException("stop") },
            )
            fail("Expected limiter wait to be cancelled")
        } catch (_: CancellationException) {
            // Expected: the finally block must still retain the partial elapsed wait.
        }

        verify(listener).onExecutionLimiterWaited(175L)
    }
}
