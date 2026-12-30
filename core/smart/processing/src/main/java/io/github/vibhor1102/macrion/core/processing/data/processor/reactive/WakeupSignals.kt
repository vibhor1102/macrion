/*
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
package io.github.vibhor1102.macrion.core.processing.data.processor.reactive

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

/**
 * Lock-free coalescing wakeup primitive for the reactive scenario scheduler.
 *
 * Producers (ImageReader frame callback, broadcast receiver, geometry listener) call [signal]
 * without blocking or allocating. The processing loop awaits either the next deadline or a signal.
 */
internal class WakeupSignals {
    private val channel = Channel<Unit>(Channel.CONFLATED)

    fun signal() {
        channel.trySend(Unit)
    }

    /** Drain any stale pending signal before awaiting the next event. */
    fun drain() {
        while (channel.tryReceive().isSuccess) {
            // Drain coalesced wakeup tokens.
        }
    }

    /**
     * Suspend until [nextWakeupNs] is reached on [nowNs] or [signal] is invoked.
     *
     * Returns true if woken by an external signal, false if woken by deadline expiry.
     */
    suspend fun awaitUntil(
        nextWakeupNs: Long,
        nowNs: () -> Long,
    ): Boolean {
        if (nextWakeupNs == Long.MAX_VALUE) {
            channel.receive()
            return true
        }

        val remainingNs = nextWakeupNs - nowNs()
        if (remainingNs <= 0L) return false
        val waitMs = (remainingNs - 1L) / NANOS_PER_MS + 1L

        val received = withTimeoutOrNull(waitMs.milliseconds) {
            channel.receive()
            true
        }
        return received == true
    }

    companion object {
        private const val NANOS_PER_MS = 1_000_000L
    }
}
