/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.sound

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SoundExecutorReuseTest {

    @Test
    fun repeatedSameUriReusesPreparedPlayerWithoutRecreatingOrRepreparing() = runTest {
        val player = mock<MediaPlayer>()
        var created = 0
        val executor = SoundExecutor(
            context = mock<Context>(),
            workerDispatcher = StandardTestDispatcher(testScheduler),
            createPlayer = { created++; player },
            reusePlayerEnabled = true,
            maxCachedPlayers = 2,
        )

        val completion = argumentCaptor<MediaPlayer.OnCompletionListener>()
        executor.playSound("content://sound/chime")
        runCurrent()
        verify(player).setOnCompletionListener(completion.capture())

        // Complete the first playback; with reuse enabled it stays warm in cache instead of releasing.
        completion.firstValue.onCompletion(player)
        runCurrent()
        verify(player, never()).release()

        // Repeat twice: once from warm cache, once while already active.
        executor.playSound("content://sound/chime")
        runCurrent()
        executor.playSound("content://sound/chime")
        runCurrent()

        assertEquals(1, created)
        verify(player, times(1)).setDataSource(any<Context>(), any<Uri>())
        verify(player, times(1)).prepare()
        verify(player, times(2)).seekTo(0)
        verify(player, times(3)).start()
        assertEquals(2L, executor.lifecycleStats().cacheHits)

        executor.stopSound()
        runCurrent()
        verify(player, times(1)).release()
        assertEquals(0, executor.lifecycleStats().cachedCount)
        assertFalse(executor.lifecycleStats().hasActivePlayer)
    }

    @Test
    fun alternatingTwoUrisStayWarmWithinBoundedCacheAndStopReleasesAll() = runTest {
        val first = mock<MediaPlayer>()
        val second = mock<MediaPlayer>()
        val pool = ArrayDeque(listOf(first, second))
        var created = 0
        val executor = SoundExecutor(
            context = mock<Context>(),
            workerDispatcher = StandardTestDispatcher(testScheduler),
            createPlayer = { created++; pool.removeFirst() },
            reusePlayerEnabled = true,
            maxCachedPlayers = 2,
        )

        repeat(4) {
            executor.playSound("content://sound/alert")
            runCurrent()
            executor.playSound("content://sound/ready")
            runCurrent()
        }

        assertEquals(2, created)
        verify(first, times(1)).prepare()
        verify(second, times(1)).prepare()
        verify(first, times(4)).start()
        verify(second, times(4)).start()
        assertEquals(6L, executor.lifecycleStats().cacheHits)
        assertEquals(1, executor.lifecycleStats().cachedCount)
        assertTrue(executor.lifecycleStats().hasActivePlayer)

        executor.stopSound()
        runCurrent()
        verify(first, times(1)).release()
        verify(second, times(1)).release()
        val stats = executor.lifecycleStats()
        assertEquals(stats.created, stats.released)
        assertEquals(0, stats.cachedCount)
        assertFalse(stats.hasActivePlayer)
    }

    @Test
    fun cacheOverflowResetsLruPlayerInsteadOfAllocatingNewNativePlayer() = runTest {
        val first = mock<MediaPlayer>()
        val second = mock<MediaPlayer>()
        val pool = ArrayDeque(listOf(first, second))
        var created = 0
        val executor = SoundExecutor(
            context = mock<Context>(),
            workerDispatcher = StandardTestDispatcher(testScheduler),
            createPlayer = { created++; pool.removeFirst() },
            reusePlayerEnabled = true,
            maxCachedPlayers = 1,
        )

        executor.playSound("content://sound/one")
        runCurrent()
        executor.playSound("content://sound/two")
        runCurrent()

        assertEquals(1, created)
        assertEquals(1L, executor.lifecycleStats().resets)
        verify(first, times(1)).reset()
        verify(first, times(2)).prepare()
        verify(first, times(2)).start()

        executor.stopSound()
        runCurrent()
        verify(first, times(1)).release()
    }

    @Test
    fun brokenCachedPlayerFallsBackToFreshPreparedPlayer() = runTest {
        val broken = mock<MediaPlayer>()
        val replacement = mock<MediaPlayer>()
        val pool = ArrayDeque(listOf(broken, replacement))
        val executor = SoundExecutor(
            context = mock<Context>(),
            workerDispatcher = StandardTestDispatcher(testScheduler),
            createPlayer = { pool.removeFirst() },
            reusePlayerEnabled = true,
            maxCachedPlayers = 2,
        )

        executor.playSound("content://sound/chime")
        runCurrent()
        doThrow(IllegalStateException("stale player")).whenever(broken).seekTo(0)

        executor.playSound("content://sound/chime")
        runCurrent()

        verify(broken).release()
        verify(replacement).prepare()
        verify(replacement).start()

        executor.stopSound()
        runCurrent()
        verify(replacement).release()
    }

    @Test
    fun staleCompletionFromPreviousReplayDoesNotParkNewerPlayback() = runTest {
        val player = mock<MediaPlayer>()
        val completionCaptor = argumentCaptor<MediaPlayer.OnCompletionListener>()
        val executor = SoundExecutor(
            context = mock<Context>(),
            workerDispatcher = StandardTestDispatcher(testScheduler),
            createPlayer = { player },
            reusePlayerEnabled = true,
            maxCachedPlayers = 2,
        )

        executor.playSound("content://sound/chime")
        runCurrent()
        executor.playSound("content://sound/chime")
        runCurrent()

        verify(player, times(2)).setOnCompletionListener(completionCaptor.capture())
        val firstCompletion = completionCaptor.allValues[0]
        val secondCompletion = completionCaptor.allValues[1]

        firstCompletion.onCompletion(player)
        runCurrent()
        assertTrue(executor.lifecycleStats().hasActivePlayer)
        assertEquals(0, executor.lifecycleStats().cachedCount)

        secondCompletion.onCompletion(player)
        runCurrent()
        assertFalse(executor.lifecycleStats().hasActivePlayer)
        assertEquals(1, executor.lifecycleStats().cachedCount)

        executor.stopSound()
        runCurrent()
        verify(player, times(1)).release()
    }

    @Test
    fun errorCallbackEvictsAndReleasesFailedPlayer() = runTest {
        val player = mock<MediaPlayer>()
        val errorCaptor = argumentCaptor<MediaPlayer.OnErrorListener>()
        val executor = SoundExecutor(
            context = mock<Context>(),
            workerDispatcher = StandardTestDispatcher(testScheduler),
            createPlayer = { player },
            reusePlayerEnabled = true,
            maxCachedPlayers = 2,
        )

        executor.playSound("content://sound/bad")
        runCurrent()
        verify(player).setOnErrorListener(errorCaptor.capture())
        assertTrue(errorCaptor.firstValue.onError(player, 1, -1004))
        runCurrent()

        verify(player, times(1)).release()
        assertFalse(executor.lifecycleStats().hasActivePlayer)
        assertEquals(0, executor.lifecycleStats().cachedCount)
    }

    @Test
    fun callerCancellationDuringCachedSeekReleasesPlayerWithoutStarting() = runTest {
        val player = mock<MediaPlayer>()
        val executor = SoundExecutor(
            context = mock<Context>(),
            workerDispatcher = StandardTestDispatcher(testScheduler),
            createPlayer = { player },
            reusePlayerEnabled = true,
            maxCachedPlayers = 2,
        )
        val completion = argumentCaptor<MediaPlayer.OnCompletionListener>()
        executor.playSound("content://sound/chime")
        runCurrent()
        verify(player).setOnCompletionListener(completion.capture())
        completion.firstValue.onCompletion(player)
        runCurrent()

        lateinit var pending: Deferred<Unit>
        whenever(player.seekTo(0)).thenAnswer { pending.cancel(); null }
        pending = async(start = CoroutineStart.UNDISPATCHED) {
            executor.playSound("content://sound/chime")
        }
        runCurrent()

        assertTrue(pending.isCancelled)
        verify(player, times(1)).start()
        verify(player, times(1)).release()
        assertEquals(0, executor.lifecycleStats().cachedCount)
        assertFalse(executor.lifecycleStats().hasActivePlayer)
    }

    @Test
    fun hostLifecycleComparison20ActionGameMacroLoop() = runTest {
        val uris = List(20) { index -> if (index % 2 == 0) "content://sound/loot" else "content://sound/boss" }
        val coldStats = runLifecycleSequence(reuseEnabled = false, uris = uris)
        val warmStats = runLifecycleSequence(reuseEnabled = true, uris = uris)

        println(
            "SOUND_LIFECYCLE_COMPARISON actions=${uris.size} " +
                "cold(created=${coldStats.created}, cacheHits=${coldStats.cacheHits}, released=${coldStats.released}) " +
                "warm(created=${warmStats.created}, cacheHits=${warmStats.cacheHits}, resets=${warmStats.resets}, released=${warmStats.released})",
        )

        assertEquals(20L, coldStats.created)
        assertEquals(0L, coldStats.cacheHits)
        assertEquals(20L, coldStats.released)

        assertEquals(2L, warmStats.created)
        assertEquals(18L, warmStats.cacheHits)
        assertEquals(0L, warmStats.resets)
        assertEquals(2L, warmStats.released)
    }

    private suspend fun kotlinx.coroutines.test.TestScope.runLifecycleSequence(
        reuseEnabled: Boolean,
        uris: List<String>,
    ): SoundExecutor.LifecycleStats {
        val executor = SoundExecutor(
            context = mock<Context>(),
            workerDispatcher = StandardTestDispatcher(testScheduler),
            createPlayer = { mock<MediaPlayer>() },
            reusePlayerEnabled = reuseEnabled,
            maxCachedPlayers = 2,
        )
        for (uri in uris) {
            executor.playSound(uri)
            runCurrent()
        }
        executor.stopSound()
        runCurrent()
        return executor.lifecycleStats()
    }
}
