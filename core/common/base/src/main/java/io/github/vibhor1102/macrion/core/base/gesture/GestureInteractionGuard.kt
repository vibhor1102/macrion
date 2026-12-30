/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.base.gesture

import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates overlay toolbar touches with gesture submission.
 *
 * Touch callbacks arrive on the main thread while gesture submission and checks may run on a
 * dedicated gesture thread. Updates are synchronized on a tiny internal lock and [isIdle] reads
 * a single volatile snapshot with zero allocations.
 */
@Singleton
class GestureInteractionGuard internal constructor(private val uptimeMillis: () -> Long) {
    @Inject constructor() : this(SystemClock::uptimeMillis)

    private class Snapshot(
        val owners: Set<Any>,
        val lastReleaseUptimeMs: Long?,
    )

    private val lock = Any()
    @Volatile private var state = Snapshot(emptySet(), null)
    private val touching = MutableStateFlow(false)

    fun onTouchStarted(owner: Any) {
        synchronized(lock) {
            val current = state
            if (owner in current.owners) return
            state = Snapshot(current.owners + owner, current.lastReleaseUptimeMs)
            touching.value = true
        }
    }

    /** Also called on cancel, hiding, or detaching a toolbar so abandoned touches cannot block playback. */
    fun onTouchFinished(owner: Any) {
        synchronized(lock) {
            val current = state
            if (owner !in current.owners) return
            val updated = current.owners - owner
            state = Snapshot(updated, uptimeMillis())
            touching.value = updated.isNotEmpty()
        }
    }

    fun isIdle(quietPeriodMs: Long = DEFAULT_QUIET_PERIOD_MS): Boolean {
        val snapshot = state
        return snapshot.owners.isEmpty() && remainingQuietPeriodMs(snapshot, quietPeriodMs) <= 0L
    }

    suspend fun awaitIdle(quietPeriodMs: Long = DEFAULT_QUIET_PERIOD_MS) {
        while (true) {
            currentCoroutineContext().ensureActive()
            val snapshot = state
            if (snapshot.owners.isNotEmpty() || touching.value) {
                touching.first { !it }
                continue
            }
            val remaining = remainingQuietPeriodMs(snapshot, quietPeriodMs)
            if (remaining <= 0L) return
            // Only pending injections wait; there is no idle worker or periodic monitoring.
            delay(remaining)
        }
    }

    private fun remainingQuietPeriodMs(snapshot: Snapshot, quietPeriodMs: Long): Long =
        snapshot.lastReleaseUptimeMs?.let { it + quietPeriodMs - uptimeMillis() } ?: 0L

    companion object {
        const val DEFAULT_QUIET_PERIOD_MS = 150L
    }
}
