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
package io.github.vibhor1102.macrion.core.common.actions.sound

import androidx.core.net.toUri
import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.resume
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class SoundExecutor internal constructor(
    private val context: Context,
    private val workerDispatcher: CoroutineDispatcher?,
    private val reusePlayerEnabled: Boolean = false,
    private val maxCachedPlayers: Int = DEFAULT_MAX_CACHED_PLAYERS,
    private val createPlayer: () -> MediaPlayer,
) {
    @Inject constructor(@ApplicationContext context: Context) : this(context, null, false, DEFAULT_MAX_CACHED_PLAYERS, ::MediaPlayer)

    internal data class LifecycleStats(
        val created: Long,
        val cacheHits: Long,
        val resets: Long,
        val released: Long,
        val cachedCount: Int,
        val hasActivePlayer: Boolean,
    )

    private class CachedPlayer(
        val uri: String,
        val parsedUri: Uri,
        val player: MediaPlayer,
    )

    // MediaPlayer operations stay on one worker thread. Neither UI cleanup nor callbacks wait for preparation.
    private val workerDelegate = lazy {
        CoroutineScope(SupervisorJob() +
            (workerDispatcher ?: Executors.newSingleThreadExecutor { task ->
                Thread(task, "MacrionSound").apply { isDaemon = true }
            }.asCoroutineDispatcher()))
    }
    private val defaultAudioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }
    private val generation = AtomicLong()
    private val cacheCapacity = maxCachedPlayers.coerceAtLeast(1)

    // All mutable player/cache/stats fields are worker-confined.
    private var activePlayer: MediaPlayer? = null
    private var activeUri: String? = null
    private var activeRequestId: Long = 0L
    private val cachedPlayers = LinkedHashMap<String, CachedPlayer>(cacheCapacity, 0.75f, true)

    private var createdCount = 0L
    private var cacheHitCount = 0L
    private var resetCount = 0L
    private var releasedCount = 0L

    @Volatile
    private var lastStats = LifecycleStats(0L, 0L, 0L, 0L, 0, false)

    internal fun lifecycleStats(): LifecycleStats = lastStats

    /** Wait for preparation and start(), not for the sound's completion. Only the scenario is suspended. */
    suspend fun playSound(soundUri: String) {
        currentCoroutineContext().ensureActive()
        suspendCancellableCoroutine<Unit> { continuation ->
            val request = generation.incrementAndGet()
            continuation.invokeOnCancellation {
                // Invalidate immediately, even while the worker is blocked in native preparation. A cancelled
                // request must neither start later nor stop a newer request that has already replaced it.
                if (generation.compareAndSet(request, request + 1)) releaseWhenCurrent(request + 1)
            }
            workerDelegate.value.launch {
                try {
                    if (generation.get() != request) return@launch
                    if (reusePlayerEnabled) {
                        playSoundReusing(soundUri, request)
                    } else {
                        playSoundCold(soundUri, request)
                    }
                } finally {
                    publishStats()
                    // Preserve best-effort sound failures, but never advance a stopped scenario.
                    if (continuation.isActive) continuation.resume(Unit)
                }
            }
        }
    }

    private fun playSoundCold(soundUri: String, request: Long) {
        var candidate: MediaPlayer? = null
        try {
            releaseActivePlayer()
            val player = createPlayer().also {
                candidate = it
                createdCount++
            }
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            player.setDataSource(context, soundUri.toUri())
            player.setOnCompletionListener { completed -> releaseWhenActive(completed) }
            player.setOnErrorListener { failed, what, extra ->
                Log.w(TAG, "MediaPlayer error: what=$what, extra=$extra")
                releaseWhenActive(failed)
                true
            }
            player.prepare()
            if (generation.get() == request) {
                activePlayer = player
                activeUri = soundUri
                activeRequestId = request
                candidate = null
                player.start()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to play sound: $soundUri", e)
            releaseActivePlayer()
        } finally {
            candidate?.let(::releasePlayer)
        }
    }

    private fun playSoundReusing(soundUri: String, request: Long) {
        // Fast path: repeating the currently active URI only needs rewind + start().
        val current = activePlayer
        val currentUri = activeUri
        if (current != null && currentUri == soundUri) {
            if (tryRestartPrepared(current, soundUri, request)) {
                if (generation.get() == request) {
                    cacheHitCount++
                } else {
                    discardActivePlayer()
                }
                return
            }
            discardActivePlayer()
        } else if (current != null && currentUri != null) {
            parkActivePlayer(current, currentUri)
        }

        // Warm path: URI already prepared in the bounded LRU cache.
        cachedPlayers.remove(soundUri)?.let { cached ->
            if (generation.get() != request) {
                releasePlayer(cached.player)
                return
            }
            if (tryRestartPrepared(cached.player, soundUri, request)) {
                if (activePlayer === cached.player && generation.get() == request) {
                    cacheHitCount++
                } else {
                    if (activePlayer === cached.player) {
                        discardActivePlayer()
                    } else {
                        releasePlayer(cached.player)
                    }
                }
                return
            }
            releasePlayer(cached.player)
        }

        // Cold path: reuse an LRU-evicted player via reset() before allocating a new one.
        var candidate: MediaPlayer? = null
        try {
            val recycled = acquireOrCreatePlayer().also { candidate = it }
            val parsedUri = soundUri.toUri()
            recycled.setAudioAttributes(defaultAudioAttributes)
            recycled.setDataSource(context, parsedUri)
            attachReuseListeners(recycled, soundUri, request)
            recycled.prepare()
            if (generation.get() == request) {
                activePlayer = recycled
                activeUri = soundUri
                activeRequestId = request
                candidate = null
                recycled.start()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to play sound: $soundUri", e)
            discardActivePlayer()
        } finally {
            candidate?.let(::releasePlayer)
        }
    }

    private fun tryRestartPrepared(player: MediaPlayer, soundUri: String, request: Long): Boolean {
        return try {
            if (generation.get() != request) return true
            attachReuseListeners(player, soundUri, request)
            player.seekTo(0)
            if (generation.get() != request) return true
            activePlayer = player
            activeUri = soundUri
            activeRequestId = request
            player.start()
            true
        } catch (e: Exception) {
            Log.w(TAG, "Cached MediaPlayer could not restart: $soundUri", e)
            false
        }
    }

    private fun attachReuseListeners(player: MediaPlayer, soundUri: String, request: Long) {
        player.setOnCompletionListener { completed ->
            workerDelegate.value.launch {
                if (activePlayer === completed && activeRequestId == request) {
                    activePlayer = null
                    activeUri = null
                    activeRequestId = 0L
                    storePreparedInCache(soundUri, completed)
                    publishStats()
                }
            }
        }
        player.setOnErrorListener { failed, what, extra ->
            Log.w(TAG, "MediaPlayer error: what=$what, extra=$extra")
            workerDelegate.value.launch {
                if (activePlayer === failed && activeRequestId == request) {
                    discardActivePlayer()
                } else {
                    evictMatchingPlayer(failed)
                }
                publishStats()
            }
            true
        }
    }

    private fun parkActivePlayer(player: MediaPlayer, uri: String) {
        activePlayer = null
        activeUri = null
        activeRequestId = 0L
        try {
            player.pause()
            storePreparedInCache(uri, player)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not pause active MediaPlayer for reuse: $uri", e)
            releasePlayer(player)
        }
    }

    private fun storePreparedInCache(uri: String, player: MediaPlayer) {
        cachedPlayers.remove(uri)?.let { previous ->
            if (previous.player !== player) releasePlayer(previous.player)
        }
        while (cachedPlayers.size >= cacheCapacity) {
            val eldest = cachedPlayers.entries.iterator().next()
            cachedPlayers.remove(eldest.key)
            releasePlayer(eldest.value.player)
        }
        cachedPlayers[uri] = CachedPlayer(uri, uri.toUri(), player)
    }

    private fun acquireOrCreatePlayer(): MediaPlayer {
        if (cachedPlayers.size >= cacheCapacity) {
            val eldest = cachedPlayers.entries.iterator().next()
            cachedPlayers.remove(eldest.key)
            try {
                eldest.value.player.reset()
                resetCount++
                return eldest.value.player
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not reset cached MediaPlayer, allocating new instance", e)
                releasePlayer(eldest.value.player)
            }
        }
        return createPlayer().also { createdCount++ }
    }

    private fun evictMatchingPlayer(target: MediaPlayer) {
        val iterator = cachedPlayers.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.player === target) {
                iterator.remove()
                releasePlayer(target)
                return
            }
        }
    }

    private fun discardActivePlayer() {
        val player = activePlayer ?: return
        activePlayer = null
        activeUri = null
        activeRequestId = 0L
        releasePlayer(player)
    }

    fun stopSound() = releaseWhenCurrent(generation.incrementAndGet())

    private fun releaseWhenCurrent(request: Long) {
        if (!workerDelegate.isInitialized()) return
        workerDelegate.value.launch {
            // A late cleanup request must not stop a newer scenario's sound.
            if (generation.get() == request) {
                releaseActivePlayer()
                releaseCachedPlayers()
                publishStats()
            }
        }
    }

    private fun releaseWhenActive(player: MediaPlayer) {
        workerDelegate.value.launch {
            if (activePlayer === player) {
                releaseActivePlayer()
                publishStats()
            }
        }
    }

    private fun releaseActivePlayer() {
        val player = activePlayer ?: return
        activePlayer = null
        activeUri = null
        activeRequestId = 0L
        releasePlayer(player)
    }

    private fun releaseCachedPlayers() {
        if (cachedPlayers.isEmpty()) return
        val entries = cachedPlayers.values.toList()
        cachedPlayers.clear()
        for (entry in entries) releasePlayer(entry.player)
    }

    private fun releasePlayer(player: MediaPlayer) {
        releasedCount++
        try {
            player.release()
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not release the sound player", error)
        }
    }

    private fun publishStats() {
        lastStats = LifecycleStats(
            created = createdCount,
            cacheHits = cacheHitCount,
            resets = resetCount,
            released = releasedCount,
            cachedCount = cachedPlayers.size,
            hasActivePlayer = activePlayer != null,
        )
    }
}

private const val DEFAULT_MAX_CACHED_PLAYERS = 2
private const val TAG = "SoundExecutor"
