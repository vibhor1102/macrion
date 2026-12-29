package io.github.vibhor1102.macrion.core.display.recorder

import android.content.Intent
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaProjectionProxyRetryTest {

    @Test
    fun exponentialBackoffBeatsFlat500msDelayOnTransientSecurityException() = runTest {
        val proxy = MediaProjectionProxy()
        val projection = mockk<MediaProjection>()
        val manager = mockk<MediaProjectionManager>()

        var calls = 0
        every { manager.getMediaProjection(any(), any()) } answers {
            if (++calls == 1) throw SecurityException("Foreground service not yet promoted")
            projection
        }

        val backoffStart = testScheduler.currentTime
        val backoffResult = proxy.getMediaProjectionWithRetryDelay(manager, -1, mockk<Intent>())
        val backoffElapsedMs = testScheduler.currentTime - backoffStart
        assertNotNull(backoffResult)
        assertEquals(16L, backoffElapsedMs)

        calls = 0
        val flatStart = testScheduler.currentTime
        val flatResult = proxy.getMediaProjectionWithRetryDelay(
            manager,
            -1,
            mockk<Intent>(),
            retryDelayMs = { 500L },
        )
        val flatElapsedMs = testScheduler.currentTime - flatStart
        assertNotNull(flatResult)
        assertEquals(500L, flatElapsedMs)
        assertTrue(flatElapsedMs > backoffElapsedMs * 20)

        println("BENCH projection_retry_attempt1: flat_ms=$flatElapsedMs backoff_ms=$backoffElapsedMs")
    }
}
