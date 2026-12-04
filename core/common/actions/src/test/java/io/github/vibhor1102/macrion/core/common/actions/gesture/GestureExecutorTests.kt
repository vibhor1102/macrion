/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.common.actions.gesture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import io.github.vibhor1102.macrion.core.base.gesture.GestureInteractionGuard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class GestureExecutorTests {
    private lateinit var service: AccessibilityService
    private lateinit var guard: GestureInteractionGuard
    private lateinit var executor: GestureExecutor
    private lateinit var callbacks: ArgumentCaptor<GestureResultCallback>

    @Before fun setup() {
        Dispatchers.setMain(StandardTestDispatcher())
        service = mock(AccessibilityService::class.java)
        `when`(service.dispatchGesture(any(), any(), any())).thenReturn(true)
        guard = GestureInteractionGuard()
        executor = GestureExecutor(guard)
        callbacks = ArgumentCaptor.forClass(GestureResultCallback::class.java)
    }

    @After fun teardown() = Dispatchers.resetMain()

    @Test fun completedCallbackReturnsSuccessWithoutRetry() = runTest {
        val pending = async { executor.dispatchGesture(service, gesture()) }
        runCurrent()
        verify(service).dispatchGesture(any(), callbacks.capture(), any())
        callbacks.value.onCompleted(null)
        assertEquals(GestureDispatchResult.COMPLETED, pending.await())
        verify(service, times(1)).dispatchGesture(any(), any(), any())
    }

    @Test fun rejectionIsRecognizedImmediatelyAndRetriedOnce() = runTest {
        `when`(service.dispatchGesture(any(), any(), any())).thenReturn(false, true)
        val pending = async { executor.dispatchGesture(service, gesture()) }
        runCurrent()
        advanceTimeBy(499)
        verify(service, times(1)).dispatchGesture(any(), any(), any())
        advanceTimeBy(1)
        runCurrent()
        verify(service, times(2)).dispatchGesture(any(), callbacks.capture(), any())
        callbacks.value.onCompleted(null)
        assertEquals(GestureDispatchResult.COMPLETED, pending.await())
        assertEquals(500L, testScheduler.currentTime)
    }

    @Test fun cancelledGestureWaitsForRecoveryAndRetriesSameGesture() = runTest {
        val gesture = gesture()
        val pending = async { executor.dispatchGesture(service, gesture) }
        runCurrent()
        verify(service).dispatchGesture(eq(gesture), callbacks.capture(), any())
        callbacks.value.onCancelled(null)
        runCurrent()
        advanceTimeBy(499)
        verify(service, times(1)).dispatchGesture(any(), any(), any())
        advanceTimeBy(1)
        runCurrent()
        verify(service, times(2)).dispatchGesture(eq(gesture), callbacks.capture(), any())
        callbacks.value.onCompleted(null)
        assertEquals(GestureDispatchResult.COMPLETED, pending.await())
    }

    @Test fun secondRejectionDoesNotRetryAgain() = runTest {
        `when`(service.dispatchGesture(any(), any(), any())).thenReturn(false)
        assertEquals(GestureDispatchResult.REJECTED, executor.dispatchGesture(service, gesture()))
        verify(service, times(2)).dispatchGesture(any(), any(), any())
    }

    @Test fun secondCancellationDoesNotRetryAgain() = runTest {
        doAnswer {
            it.getArgument<GestureResultCallback>(1).onCancelled(null)
            true
        }.`when`(service).dispatchGesture(any(), any(), any())
        assertEquals(GestureDispatchResult.CANCELLED, executor.dispatchGesture(service, gesture()))
        verify(service, times(2)).dispatchGesture(any(), any(), any())
    }

    @Test fun missingCallbackTimesOutWithoutRetryingUnknownOutcome() = runTest {
        assertEquals(GestureDispatchResult.TIMED_OUT, executor.dispatchGesture(service, gesture()))
        verify(service, times(1)).dispatchGesture(any(), any(), any())
        assertEquals(600L, testScheduler.currentTime)
    }

    @Test fun shortGestureGetsCallbackGraceInsteadOfPausingAtOneHundredMilliseconds() = runTest {
        val pending = async { executor.dispatchGesture(service, gesture(durationMs = 50)) }
        runCurrent()
        verify(service).dispatchGesture(any(), callbacks.capture(), any())
        // On-device capture showed UP arriving 118 ms after DOWN, beyond the previous 100 ms deadline.
        advanceTimeBy(150)
        assertFalse(pending.isCompleted)
        callbacks.value.onCompleted(null)
        assertEquals(GestureDispatchResult.COMPLETED, pending.await())
        verify(service, times(1)).dispatchGesture(any(), any(), any())
    }

    @Test fun longGestureIsNotDeclaredFailedAtFiveHundredMilliseconds() = runTest {
        val pending = async { executor.dispatchGesture(service, gesture(durationMs = 1_000)) }
        runCurrent()
        verify(service).dispatchGesture(any(), callbacks.capture(), any())
        advanceTimeBy(500)
        assertFalse(pending.isCompleted)
        callbacks.value.onCompleted(null)
        assertEquals(GestureDispatchResult.COMPLETED, pending.await())
    }

    @Test fun submissionExceptionDoesNotBlindlyRetry() = runTest {
        doThrow(IllegalStateException("Accessibility service unavailable"))
            .`when`(service).dispatchGesture(any(), any(), any())
        assertEquals(GestureDispatchResult.ERROR, executor.dispatchGesture(service, gesture()))
        verify(service, times(1)).dispatchGesture(any(), any(), any())
    }

    @Test fun stopDuringRecoveryCancelsRetryAndReleasesDispatchLock() = runTest {
        val pending = async { executor.dispatchGesture(service, gesture()) }
        runCurrent()
        verify(service).dispatchGesture(any(), callbacks.capture(), any())
        callbacks.value.onCancelled(null)
        runCurrent()
        pending.cancel()
        advanceTimeBy(1_000)
        verify(service, times(1)).dispatchGesture(any(), any(), any())

        val next = async { executor.dispatchGesture(service, gesture()) }
        runCurrent()
        verify(service, times(2)).dispatchGesture(any(), callbacks.capture(), any())
        callbacks.value.onCompleted(null)
        assertEquals(GestureDispatchResult.COMPLETED, next.await())
    }

    @Test fun waitingForToolbarDoesNotSubmitOrStartCallbackTimeout() = runTest {
        val owner = Any()
        guard.onTouchStarted(owner)
        val pending = async { executor.dispatchGesture(service, gesture()) }
        advanceTimeBy(10_000)
        assertFalse(pending.isCompleted)
        verify(service, never()).dispatchGesture(any(), any(), any())
        pending.cancel()
        guard.onTouchFinished(owner)
        advanceTimeBy(1_000)
        verify(service, never()).dispatchGesture(any(), any(), any())
    }

    @Test fun skipsGestureInvalidatedWhileWaitingForToolbar() = runTest {
        val owner = Any()
        guard.onTouchStarted(owner)
        var valid = true
        val pending = async { executor.dispatchGesture(service, gesture()) { valid } }
        runCurrent()

        valid = false
        guard.onTouchFinished(owner)
        ShadowSystemClock.advanceBy(Duration.ofMillis(150))

        assertEquals(GestureDispatchResult.SKIPPED, pending.await())
        verify(service, never()).dispatchGesture(any(), any(), any())
    }

    @Test fun waitsForToolbarTouchThatStartsDuringTheReadinessCheck() = runTest {
        val ready = CompletableDeferred<Boolean>()
        val pending = async { executor.dispatchGesture(service, gesture()) { ready.await() } }
        runCurrent()

        val owner = Any()
        guard.onTouchStarted(owner)
        ready.complete(true)
        runCurrent()
        verify(service, never()).dispatchGesture(any(), any(), any())

        guard.onTouchFinished(owner)
        ShadowSystemClock.advanceBy(Duration.ofMillis(150))
        runCurrent()
        verify(service).dispatchGesture(any(), callbacks.capture(), any())
        callbacks.value.onCompleted(null)
        assertEquals(GestureDispatchResult.COMPLETED, pending.await())
    }

    @Test fun skipsRetryIfCoordinatesBecomeInvalidDuringRecovery() = runTest {
        `when`(service.dispatchGesture(any(), any(), any())).thenReturn(false)
        var valid = true
        val pending = async { executor.dispatchGesture(service, gesture()) { valid } }
        runCurrent()
        verify(service, times(1)).dispatchGesture(any(), any(), any())

        valid = false

        assertEquals(GestureDispatchResult.SKIPPED, pending.await())
        verify(service, times(1)).dispatchGesture(any(), any(), any())
    }

    @Test fun retryRemainsPendingWhileToolbarIsHeld() = runTest {
        val pending = async { executor.dispatchGesture(service, gesture()) }
        runCurrent()
        verify(service).dispatchGesture(any(), callbacks.capture(), any())
        callbacks.value.onCancelled(null)
        runCurrent()
        val owner = Any()
        guard.onTouchStarted(owner)
        advanceTimeBy(5_000)
        assertFalse(pending.isCompleted)
        verify(service, times(1)).dispatchGesture(any(), any(), any())
        pending.cancel()
        guard.onTouchFinished(owner)
    }

    @Test fun timeoutBlocksFurtherSubmissionUntilLateTerminalCallback() = runTest {
        val first = async { executor.dispatchGesture(service, gesture()) }
        runCurrent()
        verify(service).dispatchGesture(any(), callbacks.capture(), any())
        val lateCallback = callbacks.value
        assertEquals(GestureDispatchResult.TIMED_OUT, first.await())
        assertEquals(GestureDispatchResult.TIMED_OUT, executor.dispatchGesture(service, gesture()))
        verify(service, times(1)).dispatchGesture(any(), any(), any())
        lateCallback.onCompleted(null)
        val second = async { executor.dispatchGesture(service, gesture()) }
        runCurrent()
        verify(service, times(2)).dispatchGesture(any(), callbacks.capture(), any())
        // Even a duplicate old callback must not release the new gesture's barrier.
        lateCallback.onCancelled(null)
        assertFalse(second.isCompleted)
        callbacks.value.onCompleted(null)
        assertEquals(GestureDispatchResult.COMPLETED, second.await())
    }

    @Test fun stopReturnsImmediatelyButRestartWaitsForAcceptedGesture() = runTest {
        val first = async { executor.dispatchGesture(service, gesture(durationMs = 5_000)) }
        runCurrent()
        verify(service).dispatchGesture(any(), callbacks.capture(), any())
        val firstCallback = callbacks.value
        first.cancel()
        first.join()
        executor.clear() // Scenario cleanup must clear only counters, not platform ownership.
        val next = async { executor.dispatchGesture(service, gesture()) }
        advanceTimeBy(1_000)
        runCurrent()
        verify(service, times(1)).dispatchGesture(any(), any(), any())
        firstCallback.onCompleted(null)
        runCurrent()
        verify(service, times(2)).dispatchGesture(any(), callbacks.capture(), any())
        callbacks.value.onCompleted(null)
        assertEquals(GestureDispatchResult.COMPLETED, next.await())
    }

    @Test fun missingCallbackAfterStopPausesRestartWithoutSendingAnotherGesture() = runTest {
        val first = async { executor.dispatchGesture(service, gesture()) }
        runCurrent()
        first.cancel()
        first.join()
        assertEquals(GestureDispatchResult.TIMED_OUT, executor.dispatchGesture(service, gesture()))
        assertEquals(GestureDispatchResult.TIMED_OUT, executor.dispatchGesture(service, gesture()))
        verify(service, times(1)).dispatchGesture(any(), any(), any())
    }

    @Test fun restartingWhileAPlatformGestureIsPendingWaitsOnlyUntilItsOriginalDeadline() = runTest {
        val first = async { executor.dispatchGesture(service, gesture()) }
        runCurrent()
        first.cancel()
        first.join()

        // A 100 ms gesture gets up to 600 ms for Android's callback.
        ShadowSystemClock.advanceBy(Duration.ofMillis(450))
        val next = async { executor.dispatchGesture(service, gesture()) }
        advanceTimeBy(149)
        assertFalse(next.isCompleted)
        advanceTimeBy(2)

        assertTrue(next.isCompleted)
        assertEquals(GestureDispatchResult.TIMED_OUT, next.await())
        verify(service, times(1)).dispatchGesture(any(), any(), any())
    }

    @Test fun reconnectRecoversUnknownOutcomeAndOldCallbackCannotReleaseNewGesture() = runTest {
        val first = async { executor.dispatchGesture(service, gesture()) }
        runCurrent()
        verify(service).dispatchGesture(any(), callbacks.capture(), any())
        val oldCallback = callbacks.value
        assertEquals(GestureDispatchResult.TIMED_OUT, first.await())
        executor.resetConnection()
        val second = async { executor.dispatchGesture(service, gesture()) }
        runCurrent()
        verify(service, times(2)).dispatchGesture(any(), callbacks.capture(), any())
        val secondCallback = callbacks.value
        oldCallback.onCompleted(null)
        second.cancel()
        second.join()
        val third = async { executor.dispatchGesture(service, gesture()) }
        runCurrent()
        verify(service, times(2)).dispatchGesture(any(), any(), any())
        secondCallback.onCancelled(null)
        runCurrent()
        verify(service, times(3)).dispatchGesture(any(), callbacks.capture(), any())
        callbacks.value.onCompleted(null)
        assertEquals(GestureDispatchResult.COMPLETED, third.await())
    }

    @Test fun reconnectDuringRecoveryDoesNotRetryOnOldConnection() = runTest {
        val pending = async { executor.dispatchGesture(service, gesture()) }
        runCurrent()
        verify(service).dispatchGesture(any(), callbacks.capture(), any())
        callbacks.value.onCancelled(null)
        runCurrent()
        executor.resetConnection()
        assertEquals(GestureDispatchResult.ERROR, pending.await())
        verify(service, times(1)).dispatchGesture(any(), any(), any())
    }

    @Test fun submissionsAreSerializedUntilPreviousGestureCompletes() = runTest {
        val first = async { executor.dispatchGesture(service, gesture()) }
        val second = async { executor.dispatchGesture(service, gesture()) }
        runCurrent()
        verify(service, times(1)).dispatchGesture(any(), callbacks.capture(), any())
        callbacks.value.onCompleted(null)
        runCurrent()
        verify(service, times(2)).dispatchGesture(any(), callbacks.capture(), any())
        callbacks.value.onCompleted(null)
        assertEquals(GestureDispatchResult.COMPLETED, first.await())
        assertEquals(GestureDispatchResult.COMPLETED, second.await())
    }

    private fun gesture(durationMs: Long = 100L): GestureDescription = GestureDescription.Builder()
        .addStroke(GestureDescription.StrokeDescription(
            Path().apply { moveTo(0f, 0f); lineTo(1f, 1f) }, 0L, durationMs,
        )).build()
}
