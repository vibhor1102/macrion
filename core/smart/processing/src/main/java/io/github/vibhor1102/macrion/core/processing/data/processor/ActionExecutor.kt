/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.processing.data.processor

import io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent as AndroidIntent
import android.util.Log

import io.github.vibhor1102.macrion.core.base.workarounds.UnblockGestureScheduler
import io.github.vibhor1102.macrion.core.base.workarounds.buildUnblockGesture
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.common.actions.gesture.BurstStroke
import io.github.vibhor1102.macrion.core.common.actions.gesture.GestureBurstCompiler
import io.github.vibhor1102.macrion.core.common.actions.gesture.GestureRetryPolicy
import io.github.vibhor1102.macrion.core.common.actions.gesture.line
import io.github.vibhor1102.macrion.core.common.actions.gesture.moveTo
import io.github.vibhor1102.macrion.core.common.actions.gesture.toGesturePath
import io.github.vibhor1102.macrion.core.common.actions.model.ActionNotificationRequest
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult
import io.github.vibhor1102.macrion.core.base.text.findCounterReferences
import io.github.vibhor1102.macrion.core.base.text.replaceCounterReferences
import io.github.vibhor1102.macrion.core.common.actions.utils.getPauseDurationMs
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Notification
import io.github.vibhor1102.macrion.core.domain.model.action.SetText
import io.github.vibhor1102.macrion.core.domain.model.action.SystemAction
import io.github.vibhor1102.macrion.core.domain.model.action.intent.putDomainExtra
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.state.ProcessingState
import io.github.vibhor1102.macrion.core.domain.model.action.ExternalAction
import io.github.vibhor1102.macrion.core.domain.model.action.PlaySound
import io.github.vibhor1102.macrion.core.domain.model.action.CaptureScreenshot
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/**
 * Execute the actions of an event.
 *
 * @param androidExecutor the executor for the actions requiring an interaction with Android.
 * @param processingState the state of the current processing (counters, enabled events...).
 * @param randomize true to randomize the actions values a bit (positions, timers...), false to be precise.
 */
internal class ActionExecutor(
    private val androidExecutor: AndroidActionExecutor,
    private val processingState: ProcessingState,
    randomize: Boolean,
    unblockWorkaroundEnabled: Boolean = false,
    private val onScreenshotRateLimitExceeded: (() -> Unit)? = null,
    private val canDispatchGesture: (() -> Boolean)? = null,
    private val canDispatchFixedGesture: (() -> Boolean)? = null,
    private val burstCompilationEnabled: Boolean = false,
) {

    init { androidExecutor.resetState() }

    private val random: Random? =
        if (randomize) Random(System.currentTimeMillis()) else null

    private val gestures = GestureActionExecutor(random, processingState::getCounterValue, ::dispatchGesture)

    private val unblockGestureScheduler: UnblockGestureScheduler? =
        if (unblockWorkaroundEnabled) UnblockGestureScheduler()
        else null


    private suspend fun dispatchGesture(
        gesture: GestureDescription,
        requiresCurrentFrame: Boolean,
        retryPolicy: GestureRetryPolicy = GestureRetryPolicy.DEFAULT,
    ): Boolean =
        withContext(Dispatchers.Main) {
            val fixedPositionGuard = canDispatchFixedGesture.takeUnless { requiresCurrentFrame }
            val readinessGuard: (suspend () -> Boolean)? = when {
                fixedPositionGuard != null -> {
                    {
                        // Check at submission, after waiting for any toolbar interaction.
                        fixedPositionGuard() || withTimeoutOrNull(DISPLAY_ROTATION_TIMEOUT_MS) {
                            while (!fixedPositionGuard()) delay(DISPLAY_ROTATION_POLL_MS)
                            true
                        } == true
                    }
                }
                canDispatchGesture != null -> {
                    { canDispatchGesture() }
                }
                else -> null
            }
            when {
                retryPolicy != GestureRetryPolicy.DEFAULT ->
                    androidExecutor.dispatchGestureWithPolicy(gesture, retryPolicy, readinessGuard ?: { true })
                readinessGuard != null -> androidExecutor.dispatchGesture(gesture, readinessGuard)
                else -> {
                    androidExecutor.dispatchGesture(gesture)
                    true
                }
            }
        }

    suspend fun onScenarioLoopFinished() {
        if (unblockGestureScheduler?.shouldTrigger() == true) {
            Log.i(TAG, "Injecting unblock gesture")
            dispatchGesture(GestureDescription.Builder().buildUnblockGesture(), requiresCurrentFrame = true)
        }
    }

    suspend fun executeActions(
        event: Event,
        results: ConditionsResults? = null,
        onActionFailed: (Int) -> Unit = {},
        onActionCompleted: () -> Unit = {},
    ): Boolean {
        if (event is ScreenEvent && canDispatchGesture?.invoke() == false) return false
        if (burstCompilationEnabled && random == null) {
            return executeActionsWithBursts(event, results, onActionFailed, onActionCompleted)
        }
        return executeActionsBaseline(event, results, onActionFailed, onActionCompleted)
    }

    private enum class SingleActionOutcome { COMPLETED, FAILED_CONTINUE, ABORT }

    private suspend fun executeActionsBaseline(
        event: Event,
        results: ConditionsResults?,
        onActionFailed: (Int) -> Unit,
        onActionCompleted: () -> Unit,
    ): Boolean {
        for ((index, action) in event.actions.withIndex()) {
            when (executeSingleAction(event, action, index, results, onActionFailed)) {
                SingleActionOutcome.COMPLETED -> onActionCompleted()
                SingleActionOutcome.FAILED_CONTINUE -> Unit
                SingleActionOutcome.ABORT -> return false
            }
        }
        return true
    }

    private suspend fun executeActionsWithBursts(
        event: Event,
        results: ConditionsResults?,
        onActionFailed: (Int) -> Unit,
        onActionCompleted: () -> Unit,
    ): Boolean {
        val compiler = GestureBurstCompiler()

        suspend fun flushBurst(): Boolean {
            val burst = compiler.flush() ?: return true
            if (burst.leadingDelayMs > 0L) delay(burst.leadingDelayMs)
            // Multi-stroke bursts must never auto-retry after acceptance: onCancelled() does not report
            // which earlier strokes landed, so retry could double-tap.
            val retryPolicy = if (burst.strokeCount > 1) {
                GestureRetryPolicy.NO_RETRY_AFTER_ACCEPT
            } else {
                GestureRetryPolicy.DEFAULT
            }
            // Only fixed-position deterministic gestures enter bursts, so frame-invalidation guard is false.
            // If skipped (returns false) or aborted/cancelled (throws CancellationException), emit 0 completions.
            if (!dispatchGesture(burst.description, requiresCurrentFrame = false, retryPolicy = retryPolicy)) {
                return false
            }
            if (burst.tailDelayMs > 0L) delay(burst.tailDelayMs)
            repeat(burst.actionCount) { onActionCompleted() }
            return true
        }

        for ((index, action) in event.actions.withIndex()) {
            currentCoroutineContext().ensureActive()
            val candidate = action.toBurstCandidate()
            if (candidate != null) {
                recordActionDiagnostic(action)
                val absorbed = when (candidate) {
                    is BurstCandidate.PauseMs -> compiler.tryAddPause(candidate.durationMs)
                    is BurstCandidate.StrokeGroup -> {
                        if (compiler.tryAddStrokeGroup(candidate.strokes, candidate.waitBeforeMs, candidate.waitAfterMs)) {
                            true
                        } else if (!compiler.isEmpty) {
                            if (!flushBurst()) return false
                            compiler.tryAddStrokeGroup(candidate.strokes, candidate.waitBeforeMs, candidate.waitAfterMs)
                        } else {
                            false
                        }
                    }
                }
                if (absorbed) continue
                // Fall back to baseline after flushing any prior burst.
                if (!flushBurst()) return false
            } else {
                if (!flushBurst()) return false
            }

            when (executeSingleAction(event, action, index, results, onActionFailed)) {
                SingleActionOutcome.COMPLETED -> onActionCompleted()
                SingleActionOutcome.FAILED_CONTINUE -> Unit
                SingleActionOutcome.ABORT -> return false
            }
        }

        return flushBurst()
    }

    private sealed interface BurstCandidate {
        data class PauseMs(val durationMs: Long) : BurstCandidate
        data class StrokeGroup(
            val strokes: List<BurstStroke>,
            val waitBeforeMs: Long,
            val waitAfterMs: Long,
        ) : BurstCandidate
    }

    private fun io.github.vibhor1102.macrion.core.domain.model.action.Action.toBurstCandidate(): BurstCandidate? =
        when (this) {
            is Click -> {
                if (positionType != Click.PositionType.USER_SELECTED || positionCounters != null) return null
                val point = position ?: return null
                val duration = pressDuration ?: return null
                val before = waitBeforeMs ?: 0L
                val after = waitAfterMs ?: 0L
                if (point.x < 0 || point.y < 0 || duration <= 0L || before < 0L || after < 0L) return null
                BurstCandidate.StrokeGroup(
                    strokes = listOf(
                        BurstStroke(
                            path = android.graphics.Path().apply { moveTo(point, random = null) },
                            durationMs = duration,
                        )
                    ),
                    waitBeforeMs = before,
                    waitAfterMs = after,
                )
            }
            is Swipe -> {
                if (fromCounters != null || toCounters != null) return null
                val start = from ?: return null
                val end = to ?: return null
                val duration = swipeDuration ?: return null
                val before = waitBeforeMs ?: 0L
                val after = waitAfterMs ?: 0L
                if (start.x < 0 || start.y < 0 || end.x < 0 || end.y < 0 || duration <= 0L || before < 0L || after < 0L) {
                    return null
                }
                val path = this.path?.toGesturePath(random = null) ?: android.graphics.Path().apply {
                    line(start, end, random = null)
                }
                BurstCandidate.StrokeGroup(
                    strokes = listOf(BurstStroke(path = path, durationMs = duration)),
                    waitBeforeMs = before,
                    waitAfterMs = after,
                )
            }
            is Pause -> {
                val duration = pauseDuration ?: return null
                if (duration < 0L) return null
                BurstCandidate.PauseMs(duration)
            }
            is SplitAction -> {
                if (!isComplete()) return null
                val strokes = ArrayList<BurstStroke>(subActions.size)
                for (sub in subActions) {
                    when (sub) {
                        is Click -> {
                            if (sub.positionType != Click.PositionType.USER_SELECTED || sub.positionCounters != null) {
                                return null
                            }
                            val point = sub.position ?: return null
                            val duration = sub.pressDuration ?: return null
                            val before = sub.waitBeforeMs ?: 0L
                            val after = sub.waitAfterMs ?: 0L
                            if (point.x < 0 || point.y < 0 || duration <= 0L || before < 0L || after < 0L) return null
                            strokes.add(
                                BurstStroke(
                                    path = android.graphics.Path().apply { moveTo(point, random = null) },
                                    durationMs = duration,
                                    startOffsetMs = before,
                                    waitAfterMs = after,
                                )
                            )
                        }
                        is Swipe -> {
                            if (sub.fromCounters != null || sub.toCounters != null) return null
                            val start = sub.from ?: return null
                            val end = sub.to ?: return null
                            val duration = sub.swipeDuration ?: return null
                            val before = sub.waitBeforeMs ?: 0L
                            val after = sub.waitAfterMs ?: 0L
                            if (start.x < 0 || start.y < 0 || end.x < 0 || end.y < 0 || duration <= 0L || before < 0L || after < 0L) {
                                return null
                            }
                            val path = sub.path?.toGesturePath(random = null) ?: android.graphics.Path().apply {
                                line(start, end, random = null)
                            }
                            strokes.add(
                                BurstStroke(
                                    path = path,
                                    durationMs = duration,
                                    startOffsetMs = before,
                                    waitAfterMs = after,
                                )
                            )
                        }
                        else -> return null
                    }
                }
                BurstCandidate.StrokeGroup(
                    strokes = strokes,
                    waitBeforeMs = 0L,
                    waitAfterMs = 0L,
                )
            }
            else -> null
        }

    private fun recordActionDiagnostic(action: io.github.vibhor1102.macrion.core.domain.model.action.Action) {
        CrashDiagnostics.record(when (action) {
            is Click -> CrashDiagnostics.Event.CLICK
            is Swipe -> CrashDiagnostics.Event.SWIPE
            is Pause -> CrashDiagnostics.Event.PAUSE
            is Intent -> CrashDiagnostics.Event.INTENT
            is ToggleEvent -> CrashDiagnostics.Event.TOGGLE_EVENT
            is ChangeCounter -> CrashDiagnostics.Event.CHANGE_COUNTER
            is ExternalAction -> CrashDiagnostics.Event.EXTERNAL_ACTION
            is Notification -> CrashDiagnostics.Event.NOTIFICATION
            is SystemAction -> CrashDiagnostics.Event.SYSTEM_ACTION
            is SetText -> CrashDiagnostics.Event.SET_TEXT
            is PlaySound -> CrashDiagnostics.Event.PLAY_SOUND
            is CaptureScreenshot -> CrashDiagnostics.Event.CAPTURE_SCREENSHOT
            is SplitAction -> CrashDiagnostics.Event.SPLIT_ACTION
        })
    }

    private suspend fun executeSingleAction(
        event: Event,
        action: io.github.vibhor1102.macrion.core.domain.model.action.Action,
        index: Int,
        results: ConditionsResults?,
        onActionFailed: (Int) -> Unit,
    ): SingleActionOutcome {
        currentCoroutineContext().ensureActive()
        recordActionDiagnostic(action)
        try {
            when (action) {
                is Click -> if (!gestures.executeClick(event, action, results)) return SingleActionOutcome.ABORT
                is Swipe -> if (!gestures.executeSwipe(action)) return SingleActionOutcome.ABORT
                is Pause -> executePause(action)
                is Intent -> executeIntent(action)
                is ToggleEvent -> executeToggleEvent(action)
                is ChangeCounter -> {
                    if (action.operationValue is CounterOperationValue.ConditionPosition &&
                        canDispatchGesture?.invoke() == false
                    ) return SingleActionOutcome.ABORT
                    executeChangeCounter(action, results)
                }
                is ExternalAction -> executeExternalAction(action)
                is Notification -> executeNotification(event, action)
                is SystemAction -> if (!executeSystemAction(action)) {
                    onActionFailed(index)
                    return SingleActionOutcome.FAILED_CONTINUE
                }
                is SetText -> if (!executeSetText(action)) {
                    onActionFailed(index)
                    return SingleActionOutcome.FAILED_CONTINUE
                }
                is PlaySound -> executePlaySound(action)
                is SplitAction -> if (!gestures.executeSplitAction(event, action, results)) return SingleActionOutcome.ABORT
                is CaptureScreenshot -> {
                    // Capture cannot resize until the current event releases its frame.
                    if (canDispatchGesture?.invoke() == false) return SingleActionOutcome.ABORT
                    when (androidExecutor.captureScreenshot(action.screenshotFolderUri, action.screenshotFolderName)) {
                        ScreenshotCaptureResult.SAVED -> Unit
                        ScreenshotCaptureResult.RATE_LIMITED -> {
                            onScreenshotRateLimitExceeded?.invoke()
                            return SingleActionOutcome.ABORT
                        }
                        ScreenshotCaptureResult.FAILED -> {
                            onActionFailed(index)
                            return SingleActionOutcome.FAILED_CONTINUE
                        }
                    }
                }
            }
        } catch (error: Exception) {
            if (error !is kotlinx.coroutines.CancellationException) CrashDiagnostics.recordFailure(error)
            throw error
        }
        return SingleActionOutcome.COMPLETED
    }

    /**
     * Execute the provided pause.
     * @param pause the pause to be executed.
     */
    private suspend fun executePause(pause: Pause) {
        delay(pause.pauseDuration!!.getPauseDurationMs(random))
    }

    /**
     * Execute the provided intent.
     * @param intent the intent to be executed.
     */
    private suspend fun executeIntent(intent: Intent) {
        val androidIntent = AndroidIntent().apply {
            action = intent.intentAction!!
            flags = intent.flags!!

            intent.componentName?.let {
                component = intent.componentName
            }

            intent.extras?.forEach { putDomainExtra(it) }
        }

        if (intent.isBroadcast) {
            withContext(Dispatchers.Main) {
                androidExecutor.sendBroadcast(androidIntent)
            }
            delay(INTENT_BROADCAST_DELAY)
        } else {
            withContext(Dispatchers.Main) {
                androidExecutor.startActivity(androidIntent)
            }
            delay(INTENT_START_ACTIVITY_DELAY)
        }
    }

    /**
     * Execute the provided toggle event.
     * @param toggleEvent the toggleEvent to be executed.
     */
    private fun executeToggleEvent(toggleEvent: ToggleEvent) {
        if (toggleEvent.toggleAll) {
            when (toggleEvent.toggleAllType) {
                ToggleEvent.ToggleType.ENABLE -> processingState.enableAll()
                ToggleEvent.ToggleType.DISABLE -> processingState.disableAll()
                ToggleEvent.ToggleType.TOGGLE -> processingState.toggleAll()
                null -> Unit
            }

            return
        }

        toggleEvent.eventToggles.forEach { eventToggle ->
            when (eventToggle.toggleType) {
                ToggleEvent.ToggleType.ENABLE -> processingState.enableEvent(eventToggle.targetEventId!!)
                ToggleEvent.ToggleType.DISABLE -> processingState.disableEvent(eventToggle.targetEventId!!)
                ToggleEvent.ToggleType.TOGGLE -> processingState.toggleEvent(eventToggle.targetEventId!!)
            }
        }
    }

    /**
     * Execute the provided change counter.
     * @param changeCounter the changeCounter action to be executed.
     */
    private fun executeChangeCounter(changeCounter: ChangeCounter, results: ConditionsResults?) {
        val oldValue = processingState.getCounterValue(changeCounter.counterName) ?: return

        val operandValue = when (val operationValue = changeCounter.operationValue) {
            is CounterOperationValue.ConditionPosition -> results?.getDetectedCoordinate(
                operationValue.conditionId ?: return, operationValue.coordinate ?: return,
            ) ?: return
            is CounterOperationValue.Counter -> processingState.getCounterValue(operationValue.value) ?: return
            is CounterOperationValue.Number -> operationValue.value
        }

        val newValue = when (changeCounter.operation) {
                ChangeCounter.OperationType.ADD -> oldValue + operandValue
                ChangeCounter.OperationType.MINUS -> oldValue - operandValue
                ChangeCounter.OperationType.SET -> operandValue
        }
        if (newValue.isFinite()) processingState.setCounterValue(changeCounter.counterName, newValue)
    }

    private fun executeExternalAction(externalAction: ExternalAction) {
        androidExecutor.fireExternalAction(externalAction.externalActionName)
    }

    private fun executeNotification(event: Event, notification: Notification) {
        val counters = buildMap {
            notification.messageText.findCounterReferences().forEach { counterName ->
                processingState.getCounterValue(counterName)?.let { counterValue ->
                    put(counterName, counterValue)
                }
            }
        }

        androidExecutor.postNotification(
            ActionNotificationRequest(
                actionId = notification.id,
                title = notification.name ?: "Macrion",
                message = notification.messageText.replaceCounterReferences(counters),
                eventId = event.id,
                groupName = event.name,
                importance = notification.channelImportance,
            )
        )
    }

    private suspend fun executeSystemAction(action: SystemAction): Boolean {
        val globalAction = when (action.type) {
            SystemAction.Type.BACK -> AccessibilityService.GLOBAL_ACTION_BACK
            SystemAction.Type.HOME -> AccessibilityService.GLOBAL_ACTION_HOME
            SystemAction.Type.RECENT_APPS -> AccessibilityService.GLOBAL_ACTION_RECENTS
        }

        return withContext(Dispatchers.Main) {
            androidExecutor.performGlobalAction(globalAction)
        }
    }

    private suspend fun executeSetText(action: SetText): Boolean {
        val counters = buildMap {
            action.text.findCounterReferences().forEach { counterName ->
                processingState.getCounterValue(counterName)?.let { counterValue ->
                    put(counterName, counterValue)
                }
            }
        }

        return withContext(Dispatchers.Main) {
            androidExecutor.writeTextOnFocusedItem(
                text = action.text.replaceCounterReferences(counters),
                validate = action.validateInput,
            )
        }
    }

    private suspend fun executePlaySound(action: PlaySound) {
        val soundUri = action.soundUri ?: return
        androidExecutor.playSound(soundUri)
    }

}

/** Tag for logs. */
private const val TAG = "ActionExecutor"
/** Waiting delay after a start activity to avoid overflowing the system. */
private const val INTENT_START_ACTIVITY_DELAY = 1000L
/** Waiting delay after a broadcast to avoid overflowing the system. */
private const val INTENT_BROADCAST_DELAY = 100L

private const val DISPLAY_ROTATION_TIMEOUT_MS = 1_000L
private const val DISPLAY_ROTATION_POLL_MS = 20L
