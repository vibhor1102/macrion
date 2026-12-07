/*
 * Copyright (C) 2024 Kevin Buzeau
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.core.processing.tests

import io.github.vibhor1102.macrion.core.domain.model.action.PositionCounters
import io.github.vibhor1102.macrion.core.domain.model.counter.ConditionCoordinate
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.NotificationManager
import android.graphics.Point
import android.graphics.Rect
import android.os.Build

import androidx.test.ext.junit.runners.AndroidJUnit4

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.common.actions.model.ActionNotificationRequest
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.CaptureScreenshot
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Notification
import io.github.vibhor1102.macrion.core.domain.model.action.PlaySound
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.core.domain.model.action.SystemAction
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.ActionExecutor
import io.github.vibhor1102.macrion.core.processing.data.processor.ConditionsResults
import io.github.vibhor1102.macrion.core.processing.data.processor.state.ProcessingState
import io.github.vibhor1102.macrion.core.processing.utils.anyNotNull
import io.github.vibhor1102.macrion.core.processing.domain.model.ProcessedConditionResult
import io.github.vibhor1102.macrion.core.domain.model.action.ExternalAction
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

import org.mockito.Mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when` as mockWhen
import org.mockito.MockitoAnnotations
import org.mockito.kotlin.*

import org.robolectric.annotation.Config

/** Test the [ActionExecutor] class. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ActionExecutorTests {

    private companion object {
        private val TEST_EVENT_ID = Identifier(databaseId = 42L)
        private const val TEST_NAME = "Action name"
        private const val TEST_DURATION = 25L
        private const val TEST_X1 = 12
        private const val TEST_X2 = 24
        private const val TEST_Y1 = 88
        private const val TEST_Y2 = 76

        fun getNewDefaultEvent(operator: Int = OR, conditions: List<ScreenCondition.Image> = emptyList(), actions: List<Action> = emptyList()) =
            ScreenEvent(TEST_EVENT_ID, Identifier(databaseId = 12L), "Name", operator, actions, conditions, true, 0, cooldownMs = 0, keepDetecting = false)

        fun getNewDefaultClickUserPos(id: Long, duration: Long = TEST_DURATION) =
            Click(Identifier(databaseId = id), TEST_EVENT_ID, TEST_NAME, 0, duration, Click.PositionType.USER_SELECTED, Point(
                TEST_X1, TEST_Y1
            ), null)
        fun getNewDefaultClickCondition(id: Long, conditionId: Long? = null) =
            Click(Identifier(databaseId = id), TEST_EVENT_ID, TEST_NAME, 1, TEST_DURATION, Click.PositionType.ON_DETECTED_CONDITION, null, conditionId?.let { Identifier(databaseId = conditionId) })
        fun getNewDefaultSwipe(id: Long) =
            Swipe(Identifier(databaseId = id), TEST_EVENT_ID, TEST_NAME, 2, TEST_DURATION, Point(TEST_X1, TEST_Y1), Point(
                TEST_X2, TEST_Y2
            ))
        fun getNewDefaultPause(id: Long) =
            Pause(Identifier(databaseId = id), TEST_EVENT_ID, TEST_NAME, 3, TEST_DURATION)
        fun getNewDefaultExternalAction(id: Long, externalActionName: String) =
            ExternalAction(Identifier(databaseId = id), TEST_EVENT_ID, TEST_NAME, 4, externalActionName)

        fun getNewDefaultCondition(id: Long) =
            ScreenCondition.Image(Identifier(databaseId = id), TEST_EVENT_ID, TEST_NAME, 0, true, 10, "path", Rect(), EXACT, null)
    }

    @Mock private lateinit var mockAndroidExecutor: AndroidActionExecutor
    @Mock private lateinit var mockProcessingState: ProcessingState

    private lateinit var actionExecutor: ActionExecutor

    private fun assertActionGesture(gesture: GestureDescription) {
        assertEquals("Gesture should contains only one stroke", 1, gesture.strokeCount)
        gesture.getStroke(0).let { stroke ->
            assertEquals("Gesture duration is invalid", TEST_DURATION, stroke.duration)
            assertEquals("Gesture start time is invalid", 0, stroke.startTime)
        }
    }

    @Before
    fun setUp() {
        MockitoAnnotations.openMocks(this)
        Dispatchers.setMain(StandardTestDispatcher())

        actionExecutor = ActionExecutor(mockAndroidExecutor, mockProcessingState, randomize = false)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test fun notificationsFromATriedEventRetainDraftIdentifiers() = runTest {
        val event = getNewDefaultEvent().copy(id = Identifier(tempId = 1))
        val notification = Notification(
            id = Identifier(tempId = 2),
            eventId = event.id,
            name = "Draft notification",
            priority = 0,
            messageText = "Preview",
            channelImportance = NotificationManager.IMPORTANCE_DEFAULT,
        )

        assertTrue(actionExecutor.executeActions(event.copy(actions = listOf(notification))))

        verify(mockAndroidExecutor).postNotification(ActionNotificationRequest(
            actionId = notification.id,
            eventId = event.id,
            title = "Draft notification",
            message = "Preview",
            groupName = event.name,
            importance = NotificationManager.IMPORTANCE_DEFAULT,
        ))
    }

    @Test fun captureConditionEdgesAndSkipUnavailableCoordinates() = runTest {
        val condition = getNewDefaultCondition(42).copy(id = Identifier(tempId = 42))
        val savedCondition = getNewDefaultCondition(42)
        val results = ConditionsResults().apply {
            addResult(condition.id, ProcessedConditionResult.Screen(
                true, true, condition, 100.0, Point(100, 200), Point(20, 40),
            ))
            addResult(savedCondition.id, ProcessedConditionResult.Screen(
                true, true, savedCondition, 100.0, Point(300, 400), Point(50, 60),
            ))
        }
        val expected = listOf(100.0, 200.0, 90.0, 180.0, 110.0, 220.0)
        ConditionCoordinate.entries.forEachIndexed { index, coordinate ->
            val change = ChangeCounter(
                Identifier(databaseId = 10), TEST_EVENT_ID, "Remember", 0, "Position$index",
                ChangeCounter.OperationType.SET,
                CounterOperationValue.ConditionPosition(condition.id, coordinate),
            )
            mockWhen(mockProcessingState.getCounterValue("Position$index")).thenReturn(0.0)
            actionExecutor.executeActions(getNewDefaultEvent(actions = listOf(change)), results)
            verify(mockProcessingState).setCounterValue("Position$index", expected[index])
            actionExecutor.executeActions(getNewDefaultEvent(actions = listOf(change)), ConditionsResults())
            verify(mockProcessingState, times(1)).setCounterValue(eq("Position$index"), any())
        }
        results.reset()
        results.addResult(condition.id, ProcessedConditionResult.Screen(true, true, condition, 100.0, Point(100, 200), Point(21, 41)))
        assertEquals(90.0, results.getDetectedCoordinate(condition.id, ConditionCoordinate.LEFT))
        assertEquals(220.0, results.getDetectedCoordinate(condition.id, ConditionCoordinate.BOTTOM))
        results.reset()
        results.addResult(condition.id, ProcessedConditionResult.Screen(true, false, condition, 0.0, Point(100, 200), Point(20, 40)))
        assertNull(results.getDetectedCoordinate(condition.id, ConditionCoordinate.CENTER_X))
    }

    @Test fun unresolvedCounterSkipsTheWholeCombinedGesture() = runTest {
        mockWhen(mockProcessingState.getCounterValue("Missing")).thenReturn(null)
        val good = getNewDefaultClickUserPos(1)
        val bad = getNewDefaultSwipe(2).copy(fromCounters = PositionCounters(x = "Missing"))
        val group = SplitAction(Identifier(databaseId = 3), TEST_EVENT_ID, "Group", 0, listOf(good, bad))
        actionExecutor.executeActions(getNewDefaultEvent(actions = listOf(group)))
        verify(mockAndroidExecutor, never()).dispatchGesture(anyNotNull())
    }

    @Test
    fun noActions() = runTest {
        val event = getNewDefaultEvent()
        actionExecutor.executeActions(event, ConditionsResults())
        verify(mockAndroidExecutor, never()).dispatchGesture(anyNotNull())
    }

    @Test
    fun execute_oneClick_notOnCondition() = runTest {
        val clickAction = getNewDefaultClickUserPos(1)
        val event = getNewDefaultEvent(actions = listOf(clickAction))

        actionExecutor.executeActions(event, ConditionsResults())

        val gestureCaptor = argumentCaptor<GestureDescription>()
        verify(mockAndroidExecutor).dispatchGesture(gestureCaptor.capture())
        assertActionGesture(gestureCaptor.lastValue)
    }

    @Test
    fun execute_oneClick_onCondition_or() = runTest {
        val clickAction = getNewDefaultClickUserPos(1)

        val condition = getNewDefaultCondition(42L)
        val event = getNewDefaultEvent(
            OR,
            conditions = listOf(condition),
            actions = listOf(clickAction),
        )

        val results = ConditionsResults()
        results.addResult(
            conditionId = condition.id,
            result = ProcessedConditionResult.Screen(
                isFulfilled = true,
                haveBeenDetected = true,
                condition = condition,
                position = Point(15, 15),
                size = Point(10, 10),
                confidenceRate = 100.0
            )
        )

        actionExecutor.executeActions(event, results)

        val gestureCaptor = argumentCaptor<GestureDescription>()
        verify(mockAndroidExecutor).dispatchGesture(gestureCaptor.capture())
        assertActionGesture(gestureCaptor.lastValue)
    }

    @Test
    fun execute_oneClick_onCondition_and() = runTest {
        val conditionValid = getNewDefaultCondition(42L)
        val conditionOther = getNewDefaultCondition(75L)
        val clickAction = getNewDefaultClickCondition(1, conditionValid.id.databaseId)

        val event = getNewDefaultEvent(
            AND,
            conditions = listOf(conditionValid, conditionOther),
            actions = listOf(clickAction),
        )
        val results = ConditionsResults()
        results.addResult(
            conditionId = conditionValid.id,
            result = ProcessedConditionResult.Screen(
                isFulfilled = true,
                haveBeenDetected = true,
                condition = conditionValid,
                position = Point(15, 15),
                size = Point(10, 10),
                confidenceRate = 100.0
            )
        )
        results.addResult(
            conditionId = conditionOther.id,
            result = ProcessedConditionResult.Screen(
                isFulfilled = true,
                haveBeenDetected = false,
                condition = conditionOther,
                position = Point(45, 45),
                size = Point(10, 10),
                confidenceRate = 98.0
            )
        )

        actionExecutor.executeActions(event, results)

        val gestureCaptor = argumentCaptor<GestureDescription>()
        verify(mockAndroidExecutor).dispatchGesture(gestureCaptor.capture())
        assertActionGesture(gestureCaptor.lastValue)
    }

    @Test
    fun execute_oneSwipe() = runTest {
        val swipeAction = getNewDefaultSwipe(1)

        actionExecutor.executeActions(
            event = getNewDefaultEvent(actions = listOf(swipeAction)),
            results = ConditionsResults(),
        )

        val gestureCaptor = argumentCaptor<GestureDescription>()
        verify(mockAndroidExecutor).dispatchGesture(gestureCaptor.capture())
        assertActionGesture(gestureCaptor.lastValue)
    }

    @Test fun soundPreparationFinishesBeforePauseAndFollowingSound() = runTest {
        val soundStarted = CompletableDeferred<Unit>()
        whenever(mockAndroidExecutor.playSound("content://sound/one")).doSuspendableAnswer { soundStarted.await() }
        val first = PlaySound(Identifier(databaseId = 1), TEST_EVENT_ID, soundUri = "content://sound/one")
        val second = PlaySound(Identifier(databaseId = 3), TEST_EVENT_ID, soundUri = "content://sound/two")
        val pending = async {
            actionExecutor.executeActions(getNewDefaultEvent(actions = listOf(first, getNewDefaultPause(2), second)))
        }
        runCurrent()
        advanceTimeBy(1_000) // Preparation takes longer than the configured pause.
        verify(mockAndroidExecutor, never()).playSound("content://sound/two")
        soundStarted.complete(Unit)
        runCurrent()
        advanceTimeBy(TEST_DURATION - 1)
        runCurrent()
        verify(mockAndroidExecutor, never()).playSound("content://sound/two")
        advanceTimeBy(1)
        runCurrent()
        verify(mockAndroidExecutor).playSound("content://sound/two")
        assertTrue(pending.await())
        assertEquals(1_000L + TEST_DURATION, currentTime)
    }

    @Test fun stopWhileWaitingForSoundStartNeverRunsFollowingAction() = runTest {
        val soundStarted = CompletableDeferred<Unit>()
        whenever(mockAndroidExecutor.playSound(any())).doSuspendableAnswer { soundStarted.await() }
        val sound = PlaySound(Identifier(databaseId = 1), TEST_EVENT_ID, soundUri = "content://sound/one")
        val pending = async {
            actionExecutor.executeActions(getNewDefaultEvent(actions = listOf(sound, getNewDefaultClickUserPos(2))))
        }
        runCurrent()
        pending.cancelAndJoin()
        soundStarted.complete(Unit)
        runCurrent()
        verify(mockAndroidExecutor, never()).dispatchGesture(anyNotNull())
    }

    @Test
    fun execute_onePause() = runTest {
        val pause = getNewDefaultPause(1)

        // Execute the pause. As the handler is waiting to the finish the pause, we should stays in EXECUTING
        actionExecutor.executeActions(
            event = getNewDefaultEvent(actions = listOf(pause)),
            results = ConditionsResults(),
        )

        // Only a pause, there should be no gestures
        verify(mockAndroidExecutor, never()).dispatchGesture(anyNotNull())
    }

    @Test
    fun execute_oneExternalAction() = runTest {
        val externalAction = getNewDefaultExternalAction(1, "Open xyz game intent")

        actionExecutor.executeActions(
            event = getNewDefaultEvent(actions = listOf(externalAction)),
            results = ConditionsResults(),
        )

        verify(mockAndroidExecutor).fireExternalAction("Open xyz game intent")
        verify(mockAndroidExecutor, never()).dispatchGesture(anyNotNull())
    }

    @Test
    fun execute_oneCaptureScreenshot() = runTest {
        mockWhen(mockAndroidExecutor.captureScreenshot(anyOrNull(), anyOrNull())).thenReturn(ScreenshotCaptureResult.SAVED)
        val screenshotAction = CaptureScreenshot(
            id = Identifier(databaseId = 1L),
            eventId = TEST_EVENT_ID,
            name = TEST_NAME,
            priority = 0,
            screenshotFolderUri = "content://custom/uri",
            screenshotFolderName = "CustomFolder",
        )

        val result = actionExecutor.executeActions(
            event = getNewDefaultEvent(actions = listOf(screenshotAction)),
            results = ConditionsResults(),
        )

        assertTrue(result)
        verify(mockAndroidExecutor).captureScreenshot("content://custom/uri", "CustomFolder")
        verify(mockAndroidExecutor, never()).dispatchGesture(anyNotNull())
    }

    @Test
    fun execute_oneCaptureScreenshot_rateLimitExceeded() = runTest {
        mockWhen(mockAndroidExecutor.captureScreenshot(anyOrNull(), anyOrNull())).thenReturn(ScreenshotCaptureResult.RATE_LIMITED)
        var rateLimitExceeded = false
        val rateLimitExecutor = ActionExecutor(
            androidExecutor = mockAndroidExecutor,
            processingState = mockProcessingState,
            randomize = false,
            onScreenshotRateLimitExceeded = { rateLimitExceeded = true },
        )
        val screenshotAction = CaptureScreenshot(
            id = Identifier(databaseId = 1L),
            eventId = TEST_EVENT_ID,
            name = TEST_NAME,
            priority = 0,
            screenshotFolderUri = null,
            screenshotFolderName = null,
        )

        val result = rateLimitExecutor.executeActions(
            event = getNewDefaultEvent(actions = listOf(screenshotAction)),
            results = ConditionsResults(),
        )

        assertFalse(result)
        assertTrue(rateLimitExceeded)
        verify(mockAndroidExecutor).captureScreenshot(null, null)
    }

    @Test
    fun failedScreenshotIsReportedAndTheNextActionRuns() = runTest {
        mockWhen(mockAndroidExecutor.captureScreenshot(anyOrNull(), anyOrNull())).thenReturn(ScreenshotCaptureResult.FAILED)
        val executor = ActionExecutor(
            mockAndroidExecutor, mockProcessingState, randomize = false,
            onScreenshotRateLimitExceeded = { error("Unexpected screenshot quota warning") },
        )
        val screenshot = CaptureScreenshot(Identifier(databaseId = 1), TEST_EVENT_ID, TEST_NAME, 0, null, null)
        val failed = mutableListOf<Int>()
        var completed = 0
        val result = executor.executeActions(
            getNewDefaultEvent(actions = listOf(screenshot, getNewDefaultExternalAction(2, "Continue"))),
            onActionFailed = { failed.add(it) },
        ) {
            completed++
        }
        assertTrue(result)
        assertEquals(listOf(0), failed)
        assertEquals(1, completed)
        verify(mockAndroidExecutor).fireExternalAction("Continue")
    }

    @Test
    fun recentsRotationKeepsRunningThePauseAndFixedClick() = runTest {
        val accessibilityIdle = CompletableDeferred<Unit>()
        var frameIsCurrent = true
        var rotationIsCurrent = true
        val executor = ActionExecutor(
            mockAndroidExecutor, mockProcessingState, randomize = false,
            canDispatchGesture = { frameIsCurrent },
            canDispatchFixedGesture = { rotationIsCurrent },
        )
        val recents = SystemAction(Identifier(databaseId = 1), TEST_EVENT_ID, TEST_NAME, 0, SystemAction.Type.RECENT_APPS)
        doAnswer { frameIsCurrent = false; true }.whenever(mockAndroidExecutor)
            .performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
        whenever(mockAndroidExecutor.dispatchGesture(anyNotNull(), any())).doSuspendableAnswer {
            accessibilityIdle.await()
            it.getArgument<suspend () -> Boolean>(1)()
        }

        var completedActionCount = 0
        val pending = async {
            executor.executeActions(getNewDefaultEvent(actions = listOf(
                recents, getNewDefaultPause(2), getNewDefaultClickUserPos(3),
            ))) { completedActionCount++ }
        }
        advanceTimeBy(100)
        assertEquals(2, completedActionCount)

        // The rotation becomes visible to the display guard while accessibility waits for idle.
        rotationIsCurrent = false
        accessibilityIdle.complete(Unit)
        runCurrent()
        assertFalse(pending.isCompleted)

        rotationIsCurrent = true
        assertTrue(pending.await())
        assertEquals(3, completedActionCount)
        verify(mockAndroidExecutor).dispatchGesture(anyNotNull(), any())
    }

    @Test
    fun screenshotAfterRecentsRotationInterruptsWithoutUsingCaptureQuota() = runTest {
        var frameIsCurrent = true
        var completedActionCount = 0
        val executor = ActionExecutor(
            mockAndroidExecutor, mockProcessingState, randomize = false,
            canDispatchGesture = { frameIsCurrent },
        )
        val recents = SystemAction(Identifier(databaseId = 1), TEST_EVENT_ID, TEST_NAME, 0, SystemAction.Type.RECENT_APPS)
        val screenshot = CaptureScreenshot(
            Identifier(databaseId = 3), TEST_EVENT_ID, TEST_NAME, 2, null, null,
        )
        doAnswer { frameIsCurrent = false; true }.whenever(mockAndroidExecutor)
            .performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)

        val completed = executor.executeActions(getNewDefaultEvent(actions = listOf(
            recents, getNewDefaultPause(2), screenshot,
        ))) { completedActionCount++ }

        assertFalse(completed)
        assertEquals(2, completedActionCount)
        verify(mockAndroidExecutor, never()).captureScreenshot(anyOrNull(), anyOrNull())
    }

    @Test
    fun rotationGuardsCounterCoordinatesInClicksSwipesAndSplitActions() = runTest {
        var frameIsCurrent = true
        val executor = ActionExecutor(
            mockAndroidExecutor, mockProcessingState, randomize = false,
            canDispatchGesture = { frameIsCurrent },
            canDispatchFixedGesture = { true },
        )
        val recents = SystemAction(Identifier(databaseId = 1), TEST_EVENT_ID, TEST_NAME, 0, SystemAction.Type.RECENT_APPS)
        doAnswer { frameIsCurrent = false; true }.whenever(mockAndroidExecutor)
            .performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)
        whenever(mockProcessingState.getCounterValue("x")).thenReturn(TEST_X1.toDouble())
        whenever(mockAndroidExecutor.dispatchGesture(anyNotNull(), any())).doSuspendableAnswer {
            it.getArgument<suspend () -> Boolean>(1)()
        }
        val click = getNewDefaultClickUserPos(2).copy(positionCounters = PositionCounters(x = "x"))
        val swipe = getNewDefaultSwipe(3).copy(fromCounters = PositionCounters(x = "x"))
        val split = SplitAction(
            Identifier(databaseId = 4), TEST_EVENT_ID, TEST_NAME, 4,
            listOf(swipe, getNewDefaultClickUserPos(5)),
        )

        for (gesture in listOf(click, swipe, split)) {
            frameIsCurrent = true
            assertFalse(executor.executeActions(getNewDefaultEvent(actions = listOf(recents, gesture))))
        }
        verify(mockAndroidExecutor, times(3)).dispatchGesture(anyNotNull(), any())
    }

    @Test
    fun rejectedGestureInterruptsTheRestOfTheEvent() = runTest {
        val frameIsCurrent = { true }
        val executor = ActionExecutor(mockAndroidExecutor, mockProcessingState, randomize = false,
            canDispatchGesture = frameIsCurrent)
        mockWhen(mockAndroidExecutor.dispatchGesture(anyNotNull(), any())).thenReturn(true, false)

        val event = getNewDefaultEvent(actions = listOf(
            getNewDefaultClickUserPos(1),
            getNewDefaultClickUserPos(2),
            getNewDefaultSwipe(3),
        ))

        assertFalse(executor.executeActions(event))
        verify(mockAndroidExecutor, times(2)).dispatchGesture(anyNotNull(), any())
    }

    @Test
    fun execute_mixed() = runTest {
        val click = getNewDefaultClickUserPos(1)
        val pause = getNewDefaultPause(2)
        val swipe = getNewDefaultSwipe(3)
        val gestureCaptor = argumentCaptor<GestureDescription>()

        // Execute the actions.
        actionExecutor.executeActions(
            event = getNewDefaultEvent(actions = listOf(click, pause, swipe)),
            results = ConditionsResults(),
        )

        // Verify the gestures executions
        verify(mockAndroidExecutor, times(2)).dispatchGesture(gestureCaptor.capture())
        assertActionGesture(gestureCaptor.firstValue)
        assertActionGesture(gestureCaptor.lastValue)
    }

    @Test
    fun execute_click_delay() = runTest {
        val executionDurationMs = 10L
        var isCompleted = false
        mockWhen(mockAndroidExecutor.dispatchGesture(anyNotNull())).doAnswer {
            runBlocking {
                // The execution is set to 10ms, but we simulate an input lag for a worst case scenario
                delay(executionDurationMs * 10)
                isCompleted = true
            }
        }

        launch(Dispatchers.IO) {
            actionExecutor.executeActions(
                event = getNewDefaultEvent(actions = listOf(getNewDefaultClickUserPos(1, executionDurationMs))),
                results = ConditionsResults(),
            )

            assertTrue("Action execution have not completed yet", isCompleted)
        }.join()
    }

    @Test
    fun execute_oneSplitAction() = runTest {
        val swipe1 = getNewDefaultSwipe(1)
        val swipe2 = getNewDefaultSwipe(2)
        val splitAction = SplitAction(
            id = Identifier(databaseId = 10L),
            eventId = TEST_EVENT_ID,
            name = "Zoom",
            priority = 0,
            subActions = listOf(swipe1, swipe2),
        )
        val gestureCaptor = argumentCaptor<GestureDescription>()

        actionExecutor.executeActions(
            event = getNewDefaultEvent(actions = listOf(splitAction)),
            results = ConditionsResults(),
        )

        verify(mockAndroidExecutor, times(1)).dispatchGesture(gestureCaptor.capture())
        assertEquals(2, gestureCaptor.firstValue.strokeCount)
    }
    @Test
    fun aConditionClickInsideMultiTouchRequiresTheSelectedConditionMatch() = runTest {
        val condition = getNewDefaultCondition(42L)
        val other = getNewDefaultCondition(75L)
        val split = SplitAction(
            id = Identifier(databaseId = 10),
            eventId = TEST_EVENT_ID,
            name = "Combined",
            priority = 0,
            subActions = listOf(
                getNewDefaultSwipe(2),
                getNewDefaultClickCondition(1, condition.id.databaseId).copy(waitBeforeMs = 40),
            ),
        )
        val event = getNewDefaultEvent(AND, listOf(condition, other), listOf(split))
        val results = ConditionsResults()
        fun addMatch(matched: ScreenCondition.Image) {
            results.addResult(
                conditionId = matched.id,
                result = ProcessedConditionResult.Screen(
                    isFulfilled = true,
                    haveBeenDetected = true,
                    condition = matched,
                    position = Point(15, 15),
                    size = Point(10, 10),
                    confidenceRate = 100.0,
                ),
            )
        }

        addMatch(other)
        actionExecutor.executeActions(event, results)
        verify(mockAndroidExecutor, never()).dispatchGesture(anyNotNull())

        addMatch(condition)
        actionExecutor.executeActions(event, results)
        val gesture = argumentCaptor<GestureDescription>()
        verify(mockAndroidExecutor).dispatchGesture(gesture.capture())
        assertEquals(2, gesture.lastValue.strokeCount)
        assertEquals(40L, gesture.lastValue.getStroke(1).startTime)
    }

    @Test
    fun splitWaitAfterStartsAtItsOwnFingerRelease() = runTest {
        val click = getNewDefaultClickUserPos(1, duration = 100).copy(waitAfterMs = 1200)
        val swipe = getNewDefaultSwipe(2).copy(swipeDuration = 800, waitBeforeMs = 200)
        val split = SplitAction(Identifier(databaseId = 10), TEST_EVENT_ID, "Combined", 0, listOf(click, swipe))
        val gesture = argumentCaptor<GestureDescription>()
        actionExecutor.executeActions(getNewDefaultEvent(actions = listOf(split)))
        verify(mockAndroidExecutor).dispatchGesture(gesture.capture())
        assertEquals(200L, gesture.firstValue.getStroke(1).startTime)
        // Dispatch is mocked; only the 300ms tail beyond the last finger is delayed here.
        assertEquals(300L, currentTime)
    }

    @Test
    fun splitRejectsInvalidChildrenInsteadOfExecutingPartialGesture() = runTest {
        val split = SplitAction(Identifier(databaseId = 10), TEST_EVENT_ID, "Combined", 0,
            listOf(getNewDefaultSwipe(1), getNewDefaultSwipe(2).copy(from = null)))
        actionExecutor.executeActions(getNewDefaultEvent(actions = listOf(split)))
        verify(mockAndroidExecutor, never()).dispatchGesture(anyNotNull())
    }

}
