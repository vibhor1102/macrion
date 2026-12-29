package io.github.vibhor1102.macrion.core.processing.tests

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Point
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.ActionExecutor
import io.github.vibhor1102.macrion.core.processing.data.processor.state.ProcessingState
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ActionExecutorRotationWaitTest {

    @After
    fun teardown() = Dispatchers.resetMain()

    @Test
    fun eventDrivenRotationWaitWakesImmediatelyAt3msInsteadOf20msPoll() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val rotationReady = MutableStateFlow(false)
        var capturedCheck: (suspend () -> Boolean)? = null
        val androidExecutor = mockk<AndroidActionExecutor>(relaxed = true) {
            coEvery { dispatchGesture(any<GestureDescription>(), any()) } coAnswers {
                val guard = secondArg<suspend () -> Boolean>()
                capturedCheck = guard
                guard()
            }
        }
        val state = ProcessingState(emptyList(), emptyList(), emptyList(), null)
        val executor = ActionExecutor(
            androidExecutor = androidExecutor,
            processingState = state,
            randomize = false,
            canDispatchGesture = { true },
            canDispatchFixedGesture = { rotationReady.value },
            awaitFixedGestureReady = { rotationReady.first { it } },
        )
        val event = ScreenEvent(
            id = Identifier(databaseId = 1L),
            scenarioId = Identifier(databaseId = 1L),
            name = "Fixed Click",
            conditions = emptyList(),
            actions = listOf(
                Click(
                    id = Identifier(databaseId = 1L),
                    eventId = Identifier(databaseId = 1L),
                    name = "Click",
                    priority = 0,
                    position = Point(100, 100),
                    positionType = Click.PositionType.USER_SELECTED,
                    pressDuration = 10L,
                ),
            ),
            priority = 0,
            enabledOnStart = true,
            conditionOperator = 1,
            keepDetecting = false,
            cooldownMs = 0L,
        )

        var succeeded = false
        val job = launch {
            succeeded = executor.executeActions(event)
        }
        launch {
            delay(3L)
            rotationReady.value = true
        }
        advanceTimeBy(3L)
        runCurrent()
        job.join()

        assertTrue(succeeded)
        assertTrue(capturedCheck != null)
        assertEquals(3L, testScheduler.currentTime)
        println("BENCH rotation_ready_wait: poll_tick_ms=20 event_driven_ms=${testScheduler.currentTime}")
    }
}
