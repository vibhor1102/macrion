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
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult.FAILED
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult.RATE_LIMITED
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult.SAVED
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.display.recorder.ScreenCaptureException
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when` as mockWhen
import org.mockito.Mockito.mock
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ScreenshotExecutorTests {

    private val storage: ScreenshotStorage = mock(ScreenshotStorage::class.java)
    private val mockDisplayRecorder: DisplayRecorder = mock(DisplayRecorder::class.java)
    private val mockSettingsRepository: SettingsRepository = mock(SettingsRepository::class.java)

    private suspend fun TestScope.executor(): ScreenshotExecutor {
        mockWhen(mockDisplayRecorder.takeScreenshot()).thenAnswer {
            Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        }
        return ScreenshotExecutor(
            storage, StandardTestDispatcher(testScheduler), mockDisplayRecorder, mockSettingsRepository,
        )
    }

    @Test
    fun captureScreenshot_underLimit_savesEachImage() = runTest {
        val executor = executor()
        mockWhen(mockSettingsRepository.getScreenshotRateLimitPerMinute()).thenReturn(3)

        repeat(3) { assertEquals(SAVED, executor.captureScreenshot(null)) }
    }

    @Test
    fun captureScreenshot_exceedsLimit_returnsRateLimited() = runTest {
        val executor = executor()
        mockWhen(mockSettingsRepository.getScreenshotRateLimitPerMinute()).thenReturn(2)

        repeat(2) { assertEquals(SAVED, executor.captureScreenshot(null)) }
        assertEquals(RATE_LIMITED, executor.captureScreenshot(null))
    }

    @Test
    fun captureScreenshot_afterReset_allowsNewCaptures() = runTest {
        val executor = executor()
        mockWhen(mockSettingsRepository.getScreenshotRateLimitPerMinute()).thenReturn(2)

        repeat(2) { assertEquals(SAVED, executor.captureScreenshot(null)) }
        assertEquals(RATE_LIMITED, executor.captureScreenshot(null))

        executor.resetState()

        assertEquals(SAVED, executor.captureScreenshot(null))
    }

    @Test
    fun captureScreenshot_limitZero_disablesLimit() = runTest {
        val executor = executor()
        mockWhen(mockSettingsRepository.getScreenshotRateLimitPerMinute()).thenReturn(0)

        repeat(25) { assertEquals(SAVED, executor.captureScreenshot(null)) }
    }

    @Test
    fun captureReadFailureIsReportedAndStillCountsTowardTheRateLimit() = runTest {
        val executor = executor()
        mockWhen(mockSettingsRepository.getScreenshotRateLimitPerMinute()).thenReturn(1)
        mockWhen(mockDisplayRecorder.takeScreenshot()).thenAnswer {
            throw ScreenCaptureException(IllegalStateException("Cannot lock frame buffer"))
        }

        assertEquals(FAILED, executor.captureScreenshot(null))
        assertEquals(RATE_LIMITED, executor.captureScreenshot(null))
    }

    @Test
    fun missingFrameAndStorageFailureAreNotReportedAsSaved() = runTest {
        val executor = executor()
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        mockWhen(mockDisplayRecorder.takeScreenshot()).thenReturn(null, bitmap)
        doAnswer { throw java.io.IOException("Disk full") }.`when`(storage).save(bitmap, null)

        assertEquals(FAILED, executor.captureScreenshot(null))
        assertEquals(FAILED, executor.captureScreenshot(null))
        assertTrue(bitmap.isRecycled)
    }

    @Test
    fun aWaitingCaptureDoesNotAllocateABitmapUntilAnEarlierWriteFinishes() = runTest {
        val executor = executor()
        val captured = mutableListOf<Bitmap>()
        mockWhen(mockDisplayRecorder.takeScreenshot()).thenAnswer {
            Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).also { captured += it }
        }

        val first = async(start = CoroutineStart.UNDISPATCHED) { executor.captureScreenshot(null) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { executor.captureScreenshot(null) }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { executor.captureScreenshot(null) }

        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)
        assertFalse(waiting.isCompleted)
        assertEquals(2, captured.size)
        runCurrent()

        assertEquals(SAVED, first.await())
        assertEquals(SAVED, second.await())
        assertEquals(SAVED, waiting.await())
        assertEquals(3, captured.size)
        assertTrue(captured.all(Bitmap::isRecycled))
    }

    @Test
    fun playbackCanCancelItsWaitWhileTheAcceptedScreenshotStillSaves() = runTest {
        val executor = executor()
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        mockWhen(mockDisplayRecorder.takeScreenshot()).thenReturn(bitmap)
        val playback = async(UnconfinedTestDispatcher(testScheduler)) { executor.captureScreenshot(null) }
        assertFalse(playback.isCompleted)

        playback.cancel()

        assertTrue(playback.isCompleted)
        assertFalse(bitmap.isRecycled)
        runCurrent()
        verify(storage).save(bitmap, null)
        assertTrue(bitmap.isRecycled)
    }
}
