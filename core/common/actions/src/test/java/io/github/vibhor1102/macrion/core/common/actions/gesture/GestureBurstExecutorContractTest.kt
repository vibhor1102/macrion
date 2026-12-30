/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.gesture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import io.github.vibhor1102.macrion.core.base.gesture.GestureInteractionGuard
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutorImpl
import io.github.vibhor1102.macrion.core.common.actions.notification.NotificationRequestExecutor
import io.github.vibhor1102.macrion.core.common.actions.screenshot.ScreenshotExecutor
import io.github.vibhor1102.macrion.core.common.actions.sound.SoundExecutor
import io.github.vibhor1102.macrion.core.common.actions.text.TextExecutor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.PrintWriter
import java.io.StringWriter

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class GestureBurstExecutorContractTest {

    private lateinit var service: AccessibilityService
    private lateinit var guard: GestureInteractionGuard
    private lateinit var gestureExecutor: GestureExecutor
    private lateinit var actionExecutor: AndroidActionExecutorImpl
    private lateinit var callbacks: ArgumentCaptor<GestureResultCallback>
    private var failurePauseCount = 0

    @Before fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        service = mock(AccessibilityService::class.java)
        `when`(service.dispatchGesture(any(), any(), any())).thenReturn(true)
        guard = GestureInteractionGuard()
        gestureExecutor = GestureExecutor(guard)
        actionExecutor = AndroidActionExecutorImpl(
            gestureExecutor = gestureExecutor,
            notificationRequestExecutor = mock(NotificationRequestExecutor::class.java),
            textExecutor = mock(TextExecutor::class.java),
            soundExecutor = mock(SoundExecutor::class.java),
            screenshotExecutor = mock(ScreenshotExecutor::class.java),
        )
        failurePauseCount = 0
        actionExecutor.init(service) { failurePauseCount++ }
        callbacks = ArgumentCaptor.forClass(GestureResultCallback::class.java)
    }

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun cancelledBurstNeverRetriesAndPausesViaFailureCallback() = runTest {
        val burst = multiStrokeBurst(strokeCount = 5)
        var thrown: CancellationException? = null
        val job = launch {
            try {
                actionExecutor.dispatchGestureWithPolicy(burst, GestureRetryPolicy.NO_RETRY_AFTER_ACCEPT)
            } catch (ex: CancellationException) {
                thrown = ex
            }
        }
        runCurrent()
        verify(service, times(1)).dispatchGesture(any(), callbacks.capture(), any())
        callbacks.value.onCancelled(burst)
        runCurrent()
        // Advance past recovery delay to confirm no delayed retry occurs.
        advanceTimeBy(1_000L)
        job.join()

        verify(service, times(1)).dispatchGesture(any(), any(), any())
        assertEquals(1, failurePauseCount)
        assertTrue(thrown != null)
        assertTrue(thrown!!.message!!.contains("CANCELLED"))
        val dump = dumpExecutor()
        assertTrue(dump, dump.contains("Cancelled=1"))
        assertTrue(dump, dump.contains("Retried=0"))
    }

    @Test fun rejectedBurstRetriesOnceBecauseNoStrokesWereAccepted() = runTest {
        `when`(service.dispatchGesture(any(), any(), any())).thenReturn(false, true)
        val burst = multiStrokeBurst(strokeCount = 4)
        val pending = async {
            actionExecutor.dispatchGestureWithPolicy(burst, GestureRetryPolicy.NO_RETRY_AFTER_ACCEPT)
        }
        runCurrent()
        verify(service, times(1)).dispatchGesture(any(), any(), any())
        advanceTimeBy(499L)
        verify(service, times(1)).dispatchGesture(any(), any(), any())
        advanceTimeBy(1L)
        runCurrent()
        verify(service, times(2)).dispatchGesture(any(), callbacks.capture(), any())
        callbacks.value.onCompleted(burst)

        assertTrue(pending.await())
        assertEquals(0, failurePauseCount)
        assertEquals(500L, testScheduler.currentTime)
        val dump = dumpExecutor()
        assertTrue(dump, dump.contains("Completed=1"))
        assertTrue(dump, dump.contains("Retried=1"))
    }

    @Test fun pairedRealExecutorBenchmark40TapsUnder400msHorizon() = runTest {
        // NOTE: Host simulated callback latency — NOT real Android Binder/InputDispatcher hardware timing.
        val simulatedCallbackOverheadMs = 30L
        val tapCount = 40
        val pressMs = 20L
        val gapMs = 10L

        val compiler = GestureBurstCompiler()
        val bursts = mutableListOf<CompiledGestureBurst>()
        for (i in 0 until tapCount) {
            val stroke = listOf(BurstStroke(Path().apply { moveTo(100f + i, 200f) }, durationMs = pressMs))
            if (!compiler.tryAddStrokeGroup(stroke, waitAfterMs = gapMs)) {
                bursts.add(compiler.flush()!!)
                assertTrue(compiler.tryAddStrokeGroup(stroke, waitAfterMs = gapMs))
            }
        }
        bursts.add(compiler.flush()!!)

        // Run baseline through the real GestureExecutor + AndroidActionExecutorImpl
        val baseService = mock(AccessibilityService::class.java)
        var baseDispatches = 0
        `when`(baseService.dispatchGesture(any(), any(), any())).thenAnswer { inv ->
            val g = inv.getArgument<GestureDescription>(0)
            val cb = inv.getArgument<GestureResultCallback>(1)
            baseDispatches++
            val end = (0 until g.strokeCount).maxOf { g.getStroke(it).startTime + g.getStroke(it).duration }
            launch {
                kotlinx.coroutines.delay(end + simulatedCallbackOverheadMs)
                cb.onCompleted(g)
            }
            true
        }
        actionExecutor.init(baseService)
        val baseStart = testScheduler.currentTime
        for (i in 0 until tapCount) {
            val single = multiStrokeBurst(strokeCount = 1, pressMs = pressMs, gapMs = 0L)
            actionExecutor.dispatchGestureWithPolicy(single, GestureRetryPolicy.DEFAULT)
            kotlinx.coroutines.delay(gapMs)
        }
        val baseElapsedMs = testScheduler.currentTime - baseStart

        // Run bursts through the real GestureExecutor + AndroidActionExecutorImpl
        val burstService = mock(AccessibilityService::class.java)
        var burstDispatches = 0
        `when`(burstService.dispatchGesture(any(), any(), any())).thenAnswer { inv ->
            val g = inv.getArgument<GestureDescription>(0)
            val cb = inv.getArgument<GestureResultCallback>(1)
            burstDispatches++
            val end = (0 until g.strokeCount).maxOf { g.getStroke(it).startTime + g.getStroke(it).duration }
            launch {
                kotlinx.coroutines.delay(end + simulatedCallbackOverheadMs)
                cb.onCompleted(g)
            }
            true
        }
        actionExecutor.init(burstService)
        val burstStart = testScheduler.currentTime
        for (burst in bursts) {
            if (burst.leadingDelayMs > 0L) kotlinx.coroutines.delay(burst.leadingDelayMs)
            actionExecutor.dispatchGestureWithPolicy(burst.description, GestureRetryPolicy.NO_RETRY_AFTER_ACCEPT)
            if (burst.tailDelayMs > 0L) kotlinx.coroutines.delay(burst.tailDelayMs)
        }
        val burstElapsedMs = testScheduler.currentTime - burstStart

        val maxBurstDuration = bursts.maxOf { it.totalGestureDurationMs }
        println("REAL_EXECUTOR_HOST_BENCHMARK_40_TAPS overheadPerDispatchMs=$simulatedCallbackOverheadMs horizonMs=${compiler.maxBurstHorizonMs}")
        println("  baseline: dispatches=$baseDispatches simulatedTotalMs=$baseElapsedMs")
        println("  burst:    dispatches=$burstDispatches maxBurstDurationMs=$maxBurstDuration simulatedTotalMs=$burstElapsedMs")
        println("  dispatchReduction=${baseDispatches.toDouble() / burstDispatches}x simulatedSpeedup=${String.format("%.2f", baseElapsedMs.toDouble() / burstElapsedMs)}x")

        assertEquals(40, baseDispatches)
        assertEquals(4, burstDispatches)
        assertTrue(maxBurstDuration <= compiler.maxBurstHorizonMs)
        assertTrue(burstElapsedMs < baseElapsedMs)
    }

    private fun multiStrokeBurst(strokeCount: Int, pressMs: Long = 20L, gapMs: Long = 10L): GestureDescription {
        val builder = CombinedGestureBuilder(random = null)
        var cursor = 0L
        for (i in 0 until strokeCount) {
            builder.addStroke(
                path = Path().apply { moveTo(10f + i, 20f) },
                durationMs = pressMs,
                waitBeforeMs = cursor,
                waitAfterMs = gapMs,
            )
            cursor += pressMs + gapMs
        }
        return builder.build().description
    }

    private fun dumpExecutor(): String {
        val sw = StringWriter()
        gestureExecutor.dump(PrintWriter(sw), "")
        return sw.toString()
    }
}
