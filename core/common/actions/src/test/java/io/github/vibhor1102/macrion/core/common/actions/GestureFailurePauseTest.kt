package io.github.vibhor1102.macrion.core.common.actions

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import io.github.vibhor1102.macrion.core.base.gesture.GestureInteractionGuard
import io.github.vibhor1102.macrion.core.common.actions.gesture.GestureExecutor
import io.github.vibhor1102.macrion.core.common.actions.notification.NotificationRequestExecutor
import io.github.vibhor1102.macrion.core.common.actions.screenshot.ScreenshotExecutor
import io.github.vibhor1102.macrion.core.common.actions.sound.SoundExecutor
import io.github.vibhor1102.macrion.core.common.actions.text.TextExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class GestureFailurePauseTest {
    private lateinit var service: AccessibilityService
    private lateinit var executor: AndroidActionExecutorImpl
    private lateinit var notifications: NotificationRequestExecutor
    private lateinit var sound: SoundExecutor
    private lateinit var screenshots: ScreenshotExecutor
    private var pauseCount = 0

    @Before fun setup() {
        Dispatchers.setMain(StandardTestDispatcher())
        service = mock(AccessibilityService::class.java)
        notifications = mock(NotificationRequestExecutor::class.java)
        sound = mock(SoundExecutor::class.java)
        screenshots = mock(ScreenshotExecutor::class.java)
        executor = AndroidActionExecutorImpl(
            GestureExecutor(GestureInteractionGuard()),
            notifications,
            mock(TextExecutor::class.java),
            sound,
            screenshots,
        )
        executor.init(service) { pauseCount++ }
    }

    @After fun teardown() = Dispatchers.resetMain()

    @Test fun repeatedRejectionPausesAndNeverRunsNextAction() = runTest {
        var nextActionRan = false
        val job = launch { executor.dispatchGesture(gesture()); nextActionRan = true }
        advanceTimeBy(501)
        runCurrent()
        assertTrue(job.isCancelled)
        assertFalse(nextActionRan)
        assertEquals(1, pauseCount)
        verify(service, times(2)).dispatchGesture(any(), any(), any())
    }

    @Test fun unknownTimeoutPausesWithoutRetryOrNextAction() = runTest {
        `when`(service.dispatchGesture(any(), any(), any())).thenReturn(true)
        var nextActionRan = false
        val job = launch { executor.dispatchGesture(gesture()); nextActionRan = true }
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(job.isCancelled)
        assertFalse(nextActionRan)
        assertEquals(1, pauseCount)
        verify(service, times(1)).dispatchGesture(any(), any(), any())
    }

    @Test fun userStopCancelsRetryWithoutReportingAnotherFailure() = runTest {
        val job = launch { executor.dispatchGesture(gesture()) }
        runCurrent()
        job.cancel()
        advanceTimeBy(1_000)
        assertEquals(0, pauseCount)
        verify(service, times(1)).dispatchGesture(any(), any(), any())
    }

    @Test fun staleGestureDoesNotPauseTheScenario() = runTest {
        executor.dispatchGesture(gesture()) { false }

        assertEquals(0, pauseCount)
        verify(service, never()).dispatchGesture(any(), any(), any())
    }

    @Test fun replacingTheConnectionDoesNotPauseItForThePreviousGesture() = runTest {
        `when`(service.dispatchGesture(any(), any(), any())).thenReturn(true)
        val previousGesture = launch { executor.dispatchGesture(gesture()) }
        runCurrent()

        val replacement = mock(AccessibilityService::class.java)
        executor.init(replacement) { pauseCount++ }
        runCurrent()

        assertTrue(previousGesture.isCancelled)
        assertEquals(0, pauseCount)
    }

    @Test fun resettingTheScenarioPreventsThePreviousGestureFromRetrying() = runTest {
        val previousGesture = launch { executor.dispatchGesture(gesture()) }
        runCurrent()
        executor.resetState()

        advanceTimeBy(1_000)
        runCurrent()

        assertTrue(previousGesture.isCancelled)
        assertEquals(0, pauseCount)
        verify(service, times(1)).dispatchGesture(any(), any(), any())
    }

    @Test fun clearingTheConnectionContinuesAfterNotificationCleanupFails() {
        doThrow(SecurityException("Notifications unavailable")).`when`(notifications).clear()

        executor.clear()
        executor.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

        verify(sound).stopSound()
        verify(screenshots).resetState()
        verify(service, never()).performGlobalAction(anyInt())
    }

    private fun gesture(): GestureDescription = GestureDescription.Builder()
        .addStroke(GestureDescription.StrokeDescription(Path().apply { moveTo(1f, 1f) }, 0L, 50L))
        .build()
}
