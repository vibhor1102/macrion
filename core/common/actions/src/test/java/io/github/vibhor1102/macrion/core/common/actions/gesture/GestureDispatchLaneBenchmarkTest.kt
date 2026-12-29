package io.github.vibhor1102.macrion.core.common.actions.gesture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Handler
import io.github.vibhor1102.macrion.core.base.gesture.GestureInteractionGuard
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutorImpl
import io.github.vibhor1102.macrion.core.common.actions.notification.NotificationRequestExecutor
import io.github.vibhor1102.macrion.core.common.actions.screenshot.ScreenshotExecutor
import io.github.vibhor1102.macrion.core.common.actions.sound.SoundExecutor
import io.github.vibhor1102.macrion.core.common.actions.text.TextExecutor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class GestureDispatchLaneBenchmarkTest {

    private val mainThreadPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FakeMain").apply { isDaemon = true }
    }
    private val mainDispatches = AtomicInteger(0)
    private val countingMainDispatcher = object : CoroutineDispatcher() {
        private val delegate = mainThreadPool.asCoroutineDispatcher()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            mainDispatches.incrementAndGet()
            delegate.dispatch(context, block)
        }
    }
    private val createdLanes = mutableListOf<HandlerThreadGestureDispatchLane>()

    private fun newDedicatedLane(): HandlerThreadGestureDispatchLane =
        HandlerThreadGestureDispatchLane().also(createdLanes::add)

    @After
    fun teardown() {
        createdLanes.forEach(HandlerThreadGestureDispatchLane::shutdown)
        createdLanes.clear()
        Dispatchers.resetMain()
        mainThreadPool.shutdownNow()
    }

    @Test(timeout = 15_000)
    fun dedicatedLaneBypassesMainThreadStallWhileBaselineBlocks() = runBlocking {
        Dispatchers.setMain(countingMainDispatcher)
        val stallEntered = CountDownLatch(1)
        val releaseStall = CountDownLatch(1)
        val mainStallFuture = mainThreadPool.submit {
            stallEntered.countDown()
            releaseStall.await(5, TimeUnit.SECONDS)
        }
        assertTrue(stallEntered.await(2, TimeUnit.SECONDS))

        val callbackHandlerSeen = AtomicReference<Handler?>(null)
        val service = mock(AccessibilityService::class.java)
        `when`(service.dispatchGesture(any(), any(), any())).thenAnswer { inv ->
            val cb = inv.getArgument<GestureResultCallback>(1)
            val handler = inv.getArgument<Handler?>(2)
            callbackHandlerSeen.set(handler)
            if (handler != null) {
                handler.post { cb.onCompleted(null) }
            } else {
                cb.onCompleted(null)
            }
            true
        }

        // Dedicated off-main lane completes immediately despite a stalled Main thread.
        val dedicatedLane = newDedicatedLane()
        val dedicatedExecutor = GestureExecutor(GestureInteractionGuard(), dedicatedLane)
        mainDispatches.set(0)

        val dedicatedStartNs = System.nanoTime()
        val dedicatedResult = dedicatedExecutor.dispatchGesture(service, gesture())
        val dedicatedElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - dedicatedStartNs)
        val dedicatedMainHops = mainDispatches.get()

        assertEquals(GestureDispatchResult.COMPLETED, dedicatedResult)
        assertNotNull(callbackHandlerSeen.get())
        assertEquals(0, dedicatedMainHops)
        assertTrue(
            "Dedicated lane should complete quickly during main stall, took ${dedicatedElapsedMs}ms",
            dedicatedElapsedMs < 150L,
        )

        // Baseline Main lane cannot even start until the 200ms Main stall finishes.
        val baselineExecutor = GestureExecutor(GestureInteractionGuard(), MainGestureDispatchLane)
        callbackHandlerSeen.set(null)
        mainDispatches.set(0)

        val baselineStartNs = System.nanoTime()
        val baselineDeferred = async { baselineExecutor.dispatchGesture(service, gesture()) }
        Thread.sleep(200L)
        val stillBlockedDuringStall = !baselineDeferred.isCompleted
        releaseStall.countDown()
        mainStallFuture.get(2, TimeUnit.SECONDS)
        val baselineResult = baselineDeferred.await()
        val baselineElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - baselineStartNs)
        val baselineMainHops = mainDispatches.get()

        assertTrue("Baseline lane should stall while Main is busy", stillBlockedDuringStall)
        assertEquals(GestureDispatchResult.COMPLETED, baselineResult)
        assertNull(callbackHandlerSeen.get())
        assertTrue("Baseline lane must hop to Main, saw $baselineMainHops", baselineMainHops >= 1)

        println(
            "BENCH gesture_dispatch_stall: " +
                "baseline_ms=$baselineElapsedMs baseline_main_hops=$baselineMainHops " +
                "dedicated_ms=$dedicatedElapsedMs dedicated_main_hops=$dedicatedMainHops"
        )
    }

    @Test(timeout = 15_000)
    fun actionExecutorSkipsMainOnSuccessAndReturnsToMainOnFailure() = runBlocking {
        Dispatchers.setMain(countingMainDispatcher)
        val lane = newDedicatedLane()
        val service = mock(AccessibilityService::class.java)
        `when`(service.dispatchGesture(any(), any(), any())).thenAnswer { inv ->
            val cb = inv.getArgument<GestureResultCallback>(1)
            val handler = inv.getArgument<Handler?>(2)
            handler?.post { cb.onCompleted(null) }
            true
        }

        val actionExecutor = AndroidActionExecutorImpl(
            GestureExecutor(GestureInteractionGuard(), lane),
            mock(NotificationRequestExecutor::class.java),
            mock(TextExecutor::class.java),
            mock(SoundExecutor::class.java),
            mock(ScreenshotExecutor::class.java),
        )
        val failureThread = AtomicReference<Thread?>(null)
        val mainThreadRef = AtomicReference<Thread?>(null)
        mainThreadPool.submit { mainThreadRef.set(Thread.currentThread()) }.get(2, TimeUnit.SECONDS)
        val failureLatch = CountDownLatch(1)
        actionExecutor.init(service) {
            failureThread.set(Thread.currentThread())
            failureLatch.countDown()
        }

        mainDispatches.set(0)
        assertTrue(actionExecutor.dispatchGesture(gesture()) { true })
        assertEquals("Happy path must not touch Dispatchers.Main", 0, mainDispatches.get())

        // Simulate two rejections to trigger onGestureFailure.
        `when`(service.dispatchGesture(any(), any(), any())).thenReturn(false)
        mainDispatches.set(0)
        val error = runCatching { actionExecutor.dispatchGesture(gesture()) { true } }.exceptionOrNull()
        assertNotNull("Repeated rejection must cancel execution", error)
        assertTrue(failureLatch.await(2, TimeUnit.SECONDS))
        assertEquals(mainThreadRef.get(), failureThread.get())
        assertTrue("Failure callback must hop to Main, saw ${mainDispatches.get()}", mainDispatches.get() >= 1)
    }

    @Test(timeout = 15_000)
    fun threadSafeGuardCoordinatesCrossThreadTouchOwnership() = runBlocking {
        val guard = GestureInteractionGuard()
        val lane = newDedicatedLane()
        val service = mock(AccessibilityService::class.java)
        `when`(service.dispatchGesture(any(), any(), any())).thenAnswer { inv ->
            val cb = inv.getArgument<GestureResultCallback>(1)
            inv.getArgument<Handler?>(2)?.post { cb.onCompleted(null) }
            true
        }

        val executor = GestureExecutor(guard, lane)
        val owner = Any()
        guard.onTouchStarted(owner)

        val deferred = async { executor.dispatchGesture(service, gesture()) }
        Thread.sleep(60L)
        assertTrue("Gesture must wait while overlay touch is held", !deferred.isCompleted)

        guard.onTouchFinished(owner)
        // ShadowSystemClock is paused in Robolectric, so advance uptime past the quiet period.
        Thread.sleep(60L)
        assertTrue("Gesture must wait during quiet period after cross-thread release", !deferred.isCompleted)
        ShadowSystemClock.advanceBy(Duration.ofMillis(GestureInteractionGuard.DEFAULT_QUIET_PERIOD_MS))

        assertEquals(GestureDispatchResult.COMPLETED, deferred.await())
    }

    private fun gesture(): GestureDescription = GestureDescription.Builder()
        .addStroke(
            GestureDescription.StrokeDescription(
                Path().apply { moveTo(10f, 10f); lineTo(12f, 12f) },
                0L,
                10L,
            ),
        )
        .build()
}
