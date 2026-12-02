/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.processing.data

import android.os.SystemClock
import io.github.vibhor1102.macrion.core.processing.domain.DebugReportTimingListener
import kotlinx.coroutines.delay
import kotlin.math.ceil
import kotlin.time.Duration.Companion.milliseconds

private const val NANOS_PER_SECOND = 1_000_000_000.0
private const val NANOS_PER_MILLISECOND = 1_000_000L

internal const val DEFAULT_MIN_PROCESSING_DURATION_NS = NANOS_PER_MILLISECOND

/** Convert a persisted rate per second to an interval. Unset and invalid limits are disabled. */
internal fun executionIntervalNs(rate: Double): Long? =
    if (!rate.isFinite() || rate <= 0.0) null else ceil(NANOS_PER_SECOND / rate).toLong()

/** Coroutine delays use whole milliseconds. Round up so the loop honors its minimum interval. */
internal fun remainingLoopDelayMs(minimumIntervalNs: Long, processingDurationNs: Long): Long {
    if (processingDurationNs >= minimumIntervalNs) return 0L
    val remainingNs = minimumIntervalNs - processingDurationNs
    return (remainingNs - 1L) / NANOS_PER_MILLISECOND + 1L
}

/** Wait between processing loops and report only delays caused by the user-configured Execution Limiter. */
internal suspend fun delayProcessingLoop(
    delayMs: Long,
    timingListener: DebugReportTimingListener?,
    isExecutionLimiterEnabled: Boolean,
    elapsedRealtimeNanos: () -> Long = SystemClock::elapsedRealtimeNanos,
    delayBlock: suspend (Long) -> Unit = { durationMs -> delay(durationMs.milliseconds) },
) {
    if (timingListener == null || !isExecutionLimiterEnabled) {
        delayBlock(delayMs)
        return
    }

    val startTimestampNs = elapsedRealtimeNanos()
    try {
        delayBlock(delayMs)
    } finally {
        timingListener.onExecutionLimiterWaited(elapsedRealtimeNanos() - startTimestampNs)
    }
}
