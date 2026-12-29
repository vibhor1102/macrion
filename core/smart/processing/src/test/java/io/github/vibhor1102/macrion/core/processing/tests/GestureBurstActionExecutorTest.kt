/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.processing.tests

import android.accessibilityservice.GestureDescription
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.common.actions.gesture.GestureRetryPolicy
import io.github.vibhor1102.macrion.core.common.actions.model.ActionNotificationRequest
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult
import kotlinx.coroutines.CancellationException
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.ActionExecutor
import io.github.vibhor1102.macrion.core.processing.data.processor.ConditionsResults
import io.github.vibhor1102.macrion.core.processing.data.processor.state.ProcessingState
import io.github.vibhor1102.macrion.core.processing.domain.model.ProcessedConditionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.PrintWriter

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class GestureBurstActionExecutorTest {

    private val scenarioId = Identifier(databaseId = 1L)
    private val eventId = Identifier(databaseId = 2L)
    private val condId = Identifier(databaseId = 99L)

    @Before fun setUp() { Dispatchers.setMain(StandardTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private data class RecordedStroke(val startMs: Long, val endMs: Long)

    private class TracingAndroidExecutor(
        private val currentTimeMs: () -> Long,
        private val simulatedDispatchOverheadMs: Long = 0L,
        private val advanceGestureDuration: Boolean = true,
    ) : AndroidActionExecutor {
        private val originMs = currentTimeMs()
        val strokes = mutableListOf<RecordedStroke>()
        val retryPolicies = mutableListOf<GestureRetryPolicy>()
        var dispatchCount = 0
        var callbackCount = 0
        var cancelOnDispatchIndex: Int? = null

        override fun init(service: android.accessibilityservice.AccessibilityService, onGestureFailure: (android.accessibilityservice.AccessibilityService) -> Unit) = Unit
        override fun resetState() = Unit
        override fun clear() = Unit
        override suspend fun dispatchGesture(gestureDescription: GestureDescription) {
            dispatchGestureWithPolicy(gestureDescription, GestureRetryPolicy.DEFAULT) { true }
        }
        override suspend fun dispatchGesture(gestureDescription: GestureDescription, canDispatch: suspend () -> Boolean): Boolean =
            dispatchGestureWithPolicy(gestureDescription, GestureRetryPolicy.DEFAULT, canDispatch)
        override suspend fun dispatchGestureWithPolicy(
            gestureDescription: GestureDescription,
            retryPolicy: GestureRetryPolicy,
            canDispatch: suspend () -> Boolean,
        ): Boolean {
            if (!canDispatch()) return false
            val dispatchStartMs = currentTimeMs() - originMs
            val currentIdx = dispatchCount++
            retryPolicies.add(retryPolicy)
            var maxEnd = 0L
            for (i in 0 until gestureDescription.strokeCount) {
                val s = gestureDescription.getStroke(i)
                val end = s.startTime + s.duration
                strokes.add(RecordedStroke(dispatchStartMs + s.startTime, dispatchStartMs + end))
                if (end > maxEnd) maxEnd = end
            }
            if (cancelOnDispatchIndex == currentIdx) {
                throw CancellationException("Gesture did not complete: CANCELLED")
            }
            if (advanceGestureDuration && maxEnd > 0L) delay(maxEnd)
            if (simulatedDispatchOverheadMs > 0L) delay(simulatedDispatchOverheadMs)
            callbackCount++
            return true
        }
        override fun performGlobalAction(globalAction: Int): Boolean = true
        override fun writeTextOnFocusedItem(text: String, validate: Boolean): Boolean = true
        override fun startActivity(intent: android.content.Intent) = Unit
        override fun sendBroadcast(intent: android.content.Intent) = Unit
        override fun postNotification(notificationRequest: ActionNotificationRequest) = Unit
        override fun fireExternalAction(externalActionName: String) = Unit
        override suspend fun playSound(soundUri: String) = Unit
        override suspend fun captureScreenshot(folderUri: String?, folderName: String?): ScreenshotCaptureResult = ScreenshotCaptureResult.SAVED
        override fun dump(writer: PrintWriter, prefix: CharSequence) = Unit
    }

    private fun click(id: Long, x: Int, y: Int, duration: Long = 20L, before: Long? = null, after: Long? = null) = Click(
        id = Identifier(databaseId = id),
        eventId = eventId,
        name = "C$id",
        priority = id.toInt(),
        pressDuration = duration,
        positionType = Click.PositionType.USER_SELECTED,
        position = Point(x, y),
        clickOnConditionId = null,
        waitBeforeMs = before,
        waitAfterMs = after,
    )

    private fun swipe(id: Long, duration: Long = 50L, before: Long? = null, after: Long? = null) = Swipe(
        id = Identifier(databaseId = id),
        eventId = eventId,
        name = "S$id",
        priority = id.toInt(),
        swipeDuration = duration,
        from = Point(10, 10),
        to = Point(100, 100),
        waitBeforeMs = before,
        waitAfterMs = after,
    )

    private fun pause(id: Long, duration: Long) = Pause(
        id = Identifier(databaseId = id),
        eventId = eventId,
        name = "P$id",
        priority = id.toInt(),
        pauseDuration = duration,
    )

    private fun dynamicClick(id: Long) = Click(
        id = Identifier(databaseId = id),
        eventId = eventId,
        name = "Dyn$id",
        priority = id.toInt(),
        pressDuration = 30L,
        positionType = Click.PositionType.ON_DETECTED_CONDITION,
        position = null,
        clickOnConditionId = condId,
    )

    private fun changeCounter(id: Long, name: String, value: Double) = ChangeCounter(
        id = Identifier(databaseId = id),
        eventId = eventId,
        name = "Cnt$id",
        priority = id.toInt(),
        counterName = name,
        operation = ChangeCounter.OperationType.ADD,
        operationValue = CounterOperationValue.Number(value),
    )

    private fun split(id: Long) = SplitAction(
        id = Identifier(databaseId = id),
        eventId = eventId,
        name = "Split$id",
        priority = id.toInt(),
        subActions = listOf(
            click(id * 10 + 1, 50, 50, duration = 40L, before = 0L, after = 60L),
            swipe(id * 10 + 2, duration = 80L, before = 20L, after = 0L),
        ),
    )

    private fun event(actions: List<Action>) = ScreenEvent(
        id = eventId,
        scenarioId = scenarioId,
        name = "BurstEvent",
        conditionOperator = AND,
        actions = actions,
        conditions = emptyList(),
        enabledOnStart = true,
        priority = 0,
        cooldownMs = 0L,
        keepDetecting = false,
    )

    private fun conditionResults(): ConditionsResults {
        val cond = ScreenCondition.Image(condId, eventId, "Target", 0, true, 10, "path", Rect(), EXACT, null)
        return ConditionsResults().apply {
            addResult(
                condId,
                ProcessedConditionResult.Screen(
                    isFulfilled = true,
                    haveBeenDetected = true,
                    condition = cond,
                    confidenceRate = 1.0,
                    position = Point(250, 250),
                    size = Point(20, 20),
                ),
            )
        }
    }

    @Test fun differentialTraceMatchesBaselineExactlyAcrossMixedActionsAndBarriers() = runTest {
        val actions = listOf(
            click(1, 10, 10, duration = 20L, before = 5L, after = 10L),
            pause(2, 15L),
            swipe(3, duration = 40L, after = 5L),
            split(4),
            click(5, 30, 30, duration = 25L),
            changeCounter(6, "score", 1.0),
            click(7, 40, 40, duration = 20L, after = 10L),
            dynamicClick(8),
            click(9, 50, 50, duration = 20L),
            pause(10, 1_500L), // Exceeds maxInBurstPauseMs -> barrier!
            click(11, 60, 60, duration = 20L),
            pause(12, 30L),
        )
        val ev = event(actions)
        val results = conditionResults()

        val baseStart = testScheduler.currentTime
        val baseTracer = TracingAndroidExecutor({ testScheduler.currentTime })
        val baseState = ProcessingState(listOf(ev), emptyList(), listOf(Counter("score", 0.0, scenarioId)), null)
        var baseCompleted = 0
        val baseExecutor = ActionExecutor(baseTracer, baseState, randomize = false, burstCompilationEnabled = false)
        assertTrue(baseExecutor.executeActions(ev, results, onActionCompleted = { baseCompleted++ }))
        val baseTotalTime = testScheduler.currentTime - baseStart

        val burstStart = testScheduler.currentTime
        val burstTracer = TracingAndroidExecutor({ testScheduler.currentTime })
        val burstState = ProcessingState(listOf(ev), emptyList(), listOf(Counter("score", 0.0, scenarioId)), null)
        var burstCompleted = 0
        val burstExecutor = ActionExecutor(burstTracer, burstState, randomize = false, burstCompilationEnabled = true)
        assertTrue(burstExecutor.executeActions(ev, results, onActionCompleted = { burstCompleted++ }))
        val burstTotalTime = testScheduler.currentTime - burstStart

        assertEquals(baseTracer.strokes, burstTracer.strokes)
        assertEquals(baseCompleted, burstCompleted)
        assertEquals(actions.size, burstCompleted)
        assertEquals(baseTotalTime, burstTotalTime)
        assertEquals(baseState.getCounterValue("score"), burstState.getCounterValue("score"))
        // Baseline: 8 gesture actions (C1, S3, Split4, C5, C7, Dyn8, C9, C11) = 8 dispatches.
        // Burst: [C1+P2+S3+Split4+C5]=1, [C7]=1, [Dyn8]=1, [C9]=1, [C11+P12]=1 -> 5 dispatches.
        assertEquals(8, baseTracer.dispatchCount)
        assertEquals(5, burstTracer.dispatchCount)
        // First burst is multi-stroke -> must use NO_RETRY_AFTER_ACCEPT; single-stroke dispatches use DEFAULT.
        assertEquals(GestureRetryPolicy.NO_RETRY_AFTER_ACCEPT, burstTracer.retryPolicies[0])
        assertTrue(burstTracer.retryPolicies.drop(1).all { it == GestureRetryPolicy.DEFAULT })
    }

    @Test fun cancelledBurstReportsZeroCompletionsAndDoesNotAdvanceToLaterActions() = runTest {
        val actions = (1..6).map { click(it.toLong(), 100, 100, duration = 20L, after = 10L) } +
            listOf(changeCounter(7, "afterCancel", 1.0))
        val ev = event(actions)
        val tracer = TracingAndroidExecutor({ testScheduler.currentTime }).apply {
            cancelOnDispatchIndex = 0
        }
        val state = ProcessingState(listOf(ev), emptyList(), listOf(Counter("afterCancel", 0.0, scenarioId)), null)
        var completed = 0
        val executor = ActionExecutor(tracer, state, randomize = false, burstCompilationEnabled = true)

        var cancelled = false
        try {
            executor.executeActions(ev, onActionCompleted = { completed++ })
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals(0, completed)
        assertEquals(1, tracer.dispatchCount)
        assertEquals(listOf(GestureRetryPolicy.NO_RETRY_AFTER_ACCEPT), tracer.retryPolicies)
        assertEquals(0.0, state.getCounterValue("afterCancel"))
    }

    @Test fun longActionExceedingHorizonFallsBackToBaselineWithoutMergingNeighbors() = runTest {
        val actions = listOf(
            click(1, 10, 10, duration = 20L, after = 10L),
            swipe(2, duration = 600L), // Exceeds 400 ms burst horizon -> baseline fallback
            click(3, 20, 20, duration = 20L),
        )
        val ev = event(actions)
        val tracer = TracingAndroidExecutor({ testScheduler.currentTime })
        val state = ProcessingState(listOf(ev), emptyList(), emptyList(), null)
        val executor = ActionExecutor(tracer, state, randomize = false, burstCompilationEnabled = true)

        assertTrue(executor.executeActions(ev))
        assertEquals(3, tracer.dispatchCount)
        assertTrue(tracer.retryPolicies.all { it == GestureRetryPolicy.DEFAULT })
    }

    @Test fun randomModeFallsBackToBaselineOneToOneDispatch() = runTest {
        val actions = (1..10).map { click(it.toLong(), 100, 100, duration = 20L) }
        val ev = event(actions)
        val tracer = TracingAndroidExecutor({ testScheduler.currentTime })
        val state = ProcessingState(listOf(ev), emptyList(), emptyList(), null)
        val executor = ActionExecutor(tracer, state, randomize = true, burstCompilationEnabled = true)
        assertTrue(executor.executeActions(ev))
        assertEquals(10, tracer.dispatchCount)
    }

    @Test fun skippedBurstReportsZeroCompletedActionsAndReturnsFalse() = runTest {
        val actions = (1..5).map { click(it.toLong(), 100, 100, duration = 20L) }
        val ev = event(actions)
        val tracer = TracingAndroidExecutor({ testScheduler.currentTime })
        val state = ProcessingState(listOf(ev), emptyList(), emptyList(), null)
        var completed = 0
        val executor = ActionExecutor(
            androidExecutor = tracer,
            processingState = state,
            randomize = false,
            canDispatchGesture = { true },
            canDispatchFixedGesture = { false },
            burstCompilationEnabled = true,
        )
        assertFalse(executor.executeActions(ev, onActionCompleted = { completed++ }))
        assertEquals(0, completed)
        assertEquals(0, tracer.dispatchCount)
    }

    @Test fun pairedHostBenchmark100ActionsShowsTenFoldDispatchReduction() = runTest {
        // Realistic long sequence: 100 fast taps (20ms press + 10ms gap).
        val actions = (1..100).map { click(it.toLong(), 100 + (it % 5) * 20, 200, duration = 20L, after = 10L) }
        val ev = event(actions)

        // Compare under simulated per-dispatch AccessibilityService IPC/ack overhead (30ms per round trip).
        // NOTE: Host simulated timing — NOT real Android hardware Binder/InputDispatcher latency.
        val simulatedOverheadMs = 30L
        val baseStart = testScheduler.currentTime
        val baseTracer = TracingAndroidExecutor({ testScheduler.currentTime }, simulatedDispatchOverheadMs = simulatedOverheadMs)
        val baseState = ProcessingState(listOf(ev), emptyList(), emptyList(), null)
        val baseExecutor = ActionExecutor(baseTracer, baseState, randomize = false, burstCompilationEnabled = false)
        assertTrue(baseExecutor.executeActions(ev))
        val baseTimeMs = testScheduler.currentTime - baseStart

        val burstStart = testScheduler.currentTime
        val burstTracer = TracingAndroidExecutor({ testScheduler.currentTime }, simulatedDispatchOverheadMs = simulatedOverheadMs)
        val burstState = ProcessingState(listOf(ev), emptyList(), emptyList(), null)
        val burstExecutor = ActionExecutor(burstTracer, burstState, randomize = false, burstCompilationEnabled = true)
        assertTrue(burstExecutor.executeActions(ev))
        val burstTimeMs = testScheduler.currentTime - burstStart

        println("HOST_BENCHMARK_SMART_100_CLICKS overheadPerDispatchMs=$simulatedOverheadMs")
        println("  baseline: dispatches=${baseTracer.dispatchCount} callbacks=${baseTracer.callbackCount} simulatedTotalMs=$baseTimeMs")
        println("  burst:    dispatches=${burstTracer.dispatchCount} callbacks=${burstTracer.callbackCount} simulatedTotalMs=$burstTimeMs")
        println("  dispatchReduction=${baseTracer.dispatchCount.toDouble() / burstTracer.dispatchCount}x simulatedSpeedup=${String.format("%.2f", baseTimeMs.toDouble() / burstTimeMs)}x")

        assertEquals(100, baseTracer.dispatchCount)
        assertEquals(10, burstTracer.dispatchCount)
        assertEquals(10, burstTracer.callbackCount)
        assertTrue(baseTimeMs > burstTimeMs)
    }
}
