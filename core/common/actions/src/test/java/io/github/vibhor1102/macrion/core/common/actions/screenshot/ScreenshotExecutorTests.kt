/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.core.common.actions.screenshot

import android.graphics.Bitmap
import android.os.Build
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.display.recorder.ScreenCaptureException
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when` as mockWhen
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ScreenshotExecutorTests {

    private val storage: ScreenshotStorage = mock(ScreenshotStorage::class.java)
    private val mockDisplayRecorder: DisplayRecorder = mock(DisplayRecorder::class.java)
    private val mockSettingsRepository: SettingsRepository = mock(SettingsRepository::class.java)

    private fun TestScope.executor() = ScreenshotExecutor(
        storage, StandardTestDispatcher(testScheduler), mockDisplayRecorder, mockSettingsRepository,
    )

    @Test
    fun captureScreenshot_underLimit_returnsTrue() = runTest {
        val executor = executor()
        mockWhen(mockSettingsRepository.getScreenshotRateLimitPerMinute()).thenReturn(3)

        assertTrue(executor.captureScreenshot(null))
        assertTrue(executor.captureScreenshot(null))
        assertTrue(executor.captureScreenshot(null))
    }

    @Test
    fun captureScreenshot_exceedsLimit_returnsFalse() = runTest {
        val executor = executor()
        mockWhen(mockSettingsRepository.getScreenshotRateLimitPerMinute()).thenReturn(2)

        assertTrue(executor.captureScreenshot(null))
        assertTrue(executor.captureScreenshot(null))
        assertFalse("Third capture within 60s should be rejected", executor.captureScreenshot(null))
    }

    @Test
    fun captureScreenshot_afterReset_allowsNewCaptures() = runTest {
        val executor = executor()
        mockWhen(mockSettingsRepository.getScreenshotRateLimitPerMinute()).thenReturn(2)

        assertTrue(executor.captureScreenshot(null))
        assertTrue(executor.captureScreenshot(null))
        assertFalse(executor.captureScreenshot(null))

        executor.resetState()

        assertTrue("After reset, fresh run should allow captures again", executor.captureScreenshot(null))
    }

    @Test
    fun captureScreenshot_limitZero_disablesLimit() = runTest {
        val executor = executor()
        mockWhen(mockSettingsRepository.getScreenshotRateLimitPerMinute()).thenReturn(0)

        for (i in 1..25) {
            assertTrue("Capture $i should succeed when rate limit is disabled (0)", executor.captureScreenshot(null))
        }
    }

    @Test
    fun captureReadFailureDoesNotStopPlaybackAndStillCountsTowardTheRateLimit() = runTest {
        val executor = executor()
        mockWhen(mockSettingsRepository.getScreenshotRateLimitPerMinute()).thenReturn(1)
        mockWhen(mockDisplayRecorder.takeScreenshot()).thenAnswer {
            throw ScreenCaptureException(IllegalStateException("Cannot lock frame buffer"))
        }

        assertTrue(executor.captureScreenshot(null))
        assertFalse(executor.captureScreenshot(null))
    }

    @Test
    fun aWaitingCaptureDoesNotAllocateABitmapUntilAnEarlierWriteFinishes() = runTest {
        val executor = executor()
        val captured = mutableListOf<Bitmap>()
        mockWhen(mockDisplayRecorder.takeScreenshot()).thenAnswer {
            Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).also { captured += it }
        }

        assertTrue(executor.captureScreenshot(null))
        assertTrue(executor.captureScreenshot(null))
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { executor.captureScreenshot(null) }

        assertFalse(waiting.isCompleted)
        assertEquals(2, captured.size)
        runCurrent()

        assertTrue(waiting.await())
        assertEquals(3, captured.size)
        assertTrue(captured.all(Bitmap::isRecycled))
    }
}
