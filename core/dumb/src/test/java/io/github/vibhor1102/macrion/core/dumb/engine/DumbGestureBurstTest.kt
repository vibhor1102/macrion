/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.dumb.engine

import android.accessibilityservice.GestureDescription
import android.graphics.Point
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.common.actions.gesture.GestureRetryPolicy
import io.github.vibhor1102.macrion.core.common.actions.model.ActionNotificationRequest
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.PrintWriter

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [29])
class DumbGestureBurstTest {

    private val scenarioId = Identifier(databaseId = 1L)

    @Before fun setUp() { Dispatchers.setMain(StandardTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private data class RecordedStroke(val startMs: Long, val endMs: Long)

    private class TracingExecutor(private val currentTimeMs: () -> Long) : AndroidActionExecutor {
        private val originMs = currentTimeMs()
        val strokes = mutableListOf<RecordedStroke>()
        val retryPolicies = mutableListOf<GestureRetryPolicy>()
        var dispatchCount = 0

        override fun init(service: android.accessibilityservice.AccessibilityService, onGestureFailure: (android.accessibilityservice.AccessibilityService) -> Unit) = Unit
        override fun resetState() = Unit
        override fun clear() = Unit
        override suspend fun dispatchGesture(gestureDescription: GestureDescription) {
            dispatchGestureWithPolicy(gestureDescription, GestureRetryPolicy.DEFAULT)
        }
        override suspend fun dispatchGesture(gestureDescription: GestureDescription, canDispatch: suspend () -> Boolean): Boolean =
            dispatchGestureWithPolicy(gestureDescription, GestureRetryPolicy.DEFAULT, canDispatch)
        override suspend fun dispatchGestureWithPolicy(
            gestureDescription: GestureDescription,
            retryPolicy: GestureRetryPolicy,
            canDispatch: suspend () -> Boolean,
        ): Boolean {
            if (!canDispatch()) return false
            val start = currentTimeMs() - originMs
            dispatchCount++
            retryPolicies.add(retryPolicy)
            var maxEnd = 0L
            for (i in 0 until gestureDescription.strokeCount) {
                val s = gestureDescription.getStroke(i)
                val end = s.startTime + s.duration
                strokes.add(RecordedStroke(start + s.startTime, start + end))
                if (end > maxEnd) maxEnd = end
            }
            if (maxEnd > 0L) delay(maxEnd)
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

    @Test fun repeatedDumbClickCompilesToBoundedBurstsWithExactTiming() = runTest {
        val actions = listOf(
            DumbAction.DumbClick(
                id = Identifier(databaseId = 10L),
                scenarioId = scenarioId,
                name = "Rapid",
                repeatCount = 25,
                isRepeatInfinite = false,
                repeatDelayMs = 10L,
                position = Point(100, 100),
                pressDurationMs = 20L,
                waitBeforeMs = 5L,
                waitAfterMs = 15L,
            ),
            DumbAction.DumbPause(
                id = Identifier(databaseId = 11L),
                scenarioId = scenarioId,
                name = "ShortPause",
                pauseDurationMs = 25L,
            ),
            DumbAction.DumbSwipe(
                id = Identifier(databaseId = 12L),
                scenarioId = scenarioId,
                name = "Swipe",
                repeatCount = 2,
                isRepeatInfinite = false,
                repeatDelayMs = 5L,
                fromPosition = Point(10, 10),
                toPosition = Point(200, 200),
                swipeDurationMs = 40L,
            ),
        )

        val baseStart = testScheduler.currentTime
        val baseTracer = TracingExecutor { testScheduler.currentTime }
        val baseExecutor = DumbActionExecutor(baseTracer).apply { setBurstCompilationEnabled(false) }
        baseExecutor.executeDumbActions(actions, randomize = false)
        val baseElapsed = testScheduler.currentTime - baseStart

        val burstStart = testScheduler.currentTime
        val burstTracer = TracingExecutor { testScheduler.currentTime }
        val burstExecutor = DumbActionExecutor(burstTracer).apply { setBurstCompilationEnabled(true) }
        burstExecutor.executeDumbActions(actions, randomize = false)
        val burstElapsed = testScheduler.currentTime - burstStart

        assertEquals(baseTracer.strokes, burstTracer.strokes)
        assertEquals(baseElapsed, burstElapsed)
        // 25 clicks + 2 swipes = 27 baseline dispatches -> 3 bursts (10, 10, 7)
        assertEquals(27, baseTracer.dispatchCount)
        assertEquals(3, burstTracer.dispatchCount)
        assertEquals(List(3) { GestureRetryPolicy.NO_RETRY_AFTER_ACCEPT }, burstTracer.retryPolicies)
    }

    @Test fun randomizedDumbActionsFallBackToBaselineDispatch() = runTest {
        val actions = listOf(
            DumbAction.DumbClick(
                id = Identifier(databaseId = 20L),
                scenarioId = scenarioId,
                name = "Rand",
                repeatCount = 10,
                isRepeatInfinite = false,
                repeatDelayMs = 0L,
                position = Point(50, 50),
                pressDurationMs = 20L,
            ),
        )
        val tracer = TracingExecutor { testScheduler.currentTime }
        val executor = DumbActionExecutor(tracer).apply { setBurstCompilationEnabled(true) }
        executor.executeDumbActions(actions, randomize = true)
        assertEquals(10, tracer.dispatchCount)
    }
}
