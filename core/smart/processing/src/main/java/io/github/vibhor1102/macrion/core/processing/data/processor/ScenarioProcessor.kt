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

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.annotation.VisibleForTesting

import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.state.ProcessingState
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.domain.DebugReportTimingListener
import io.github.vibhor1102.macrion.core.processing.domain.EventOccurrenceTiming
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingListener
import io.github.vibhor1102.macrion.core.processing.domain.model.ProcessedConditionResult

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield

/**
 * Process a screen image and tries to detect the list of [ScreenEvent] on it.
 *
 * @param imageDetector the detector for images.
 * @param randomize true to randomize the actions values a bit to avoid being taken for a bot.
 * @param screenEvents the list of scenario events to be detected.
 * @param bitmapSupplier provides the conditions bitmaps.
 * @param androidExecutor execute the actions requiring an interaction with Android.
 * @param onStopRequested called when an end condition of the scenario have been reached or all events are disabled.
 * @param progressListener the object to notify for detection progress. Can be null if not required.
 */
internal class ScenarioProcessor(
    private val processingTag: String,
    private val imageDetector: ImageDetector,
    scalingManager: ScalingManager,
    randomize: Boolean,
    screenEvents: List<ScreenEvent>,
    triggerEvents: List<TriggerEvent>,
    counters: List<Counter>,
    private val bitmapSupplier: suspend (String, Int, Int) -> Bitmap?,
    androidExecutor: AndroidActionExecutor,
    unblockWorkaroundEnabled: Boolean = false,
    private val onStopRequested: () -> Unit,
    private val onScreenshotRateLimitExceeded: (() -> Unit)? = null,
    private val progressListener: SmartProcessingListener?,
    private val debugReportTimingListener: DebugReportTimingListener? = null,
    private val reportSessionStartNs: Long? = null,
    private val elapsedRealtimeNanos: () -> Long = SystemClock::elapsedRealtimeNanos,
    private val canDispatchGesture: (() -> Boolean)? = null,
    canDispatchFixedGesture: (() -> Boolean)? = null,
) {

    /** Handle the processing state of the scenario. */
    @VisibleForTesting internal val processingState: ProcessingState = ProcessingState(
        screenEvents = screenEvents,
        triggerEvents = triggerEvents,
        counters = counters,
        progressListener = progressListener,
    )
    /** Tracks whether the current screen frame was passed to [imageDetector] during this loop. */
    private var activeScreenBitmap: Bitmap? = null

    /** Check conditions and tell if they are fulfilled. */
    private val conditionsVerifier = ConditionsVerifier(
        state = processingState,
        imageDetector = imageDetector,
        scalingManager = scalingManager,
        bitmapSupplier = bitmapSupplier,
        progressListener = progressListener,
        debugReportTimingListener = debugReportTimingListener,
        onBeforeScreenDetection = { ensureScreenBitmapBound() },
    )
    private var pendingScreenFrame: Bitmap? = null

    private fun ensureScreenBitmapBound() {
        val frame = pendingScreenFrame ?: return
        if (activeScreenBitmap === frame) return
        imageDetector.setScreenBitmap(frame, processingTag)
        activeScreenBitmap = frame
    }
    /** Execute the detected event actions. */
    private val actionExecutor = ActionExecutor(
        androidExecutor = androidExecutor,
        processingState = processingState,
        randomize = randomize,
        unblockWorkaroundEnabled = unblockWorkaroundEnabled,
        onScreenshotRateLimitExceeded = onScreenshotRateLimitExceeded,
        canDispatchGesture = canDispatchGesture,
        canDispatchFixedGesture = canDispatchFixedGesture,
    )

    fun onScenarioStart(context: Context) {
        conditionsVerifier.clearScreenResults()
        conditionsVerifier.clearBatchHandles()
        imageDetector.clearPreparedTemplates()
        processingState.onProcessingStarted(context)
    }

    fun onScenarioEnd() {
        conditionsVerifier.clearScreenResults()
        conditionsVerifier.clearBatchHandles()
        imageDetector.clearPreparedTemplates()
        processingState.onProcessingStopped()
    }

    fun onCaptureGeometryChanged() {
        conditionsVerifier.clearScreenResults()
        conditionsVerifier.clearBatchHandles()
        imageDetector.clearPreparedTemplates()
        processingState.clearScreenConditionResults()
    }

    /** Outcome of a strictly synchronous, non-suspending borrowed-Image evaluation pass. */
    sealed interface BorrowedFrameEvaluation {
        data class NoMatch(
            val staged: ConditionsVerifier.StagedBatchUpdates = ConditionsVerifier.StagedBatchUpdates(),
            val needsReplayRetention: Boolean = false,
        ) : BorrowedFrameEvaluation
        data object NeedsFallback : BorrowedFrameEvaluation
        data object AllEventsDisabled : BorrowedFrameEvaluation
        data class Matched(
            val event: ScreenEvent,
            val results: ConditionsResults,
            val detectedAtNs: Long?,
            val staged: ConditionsVerifier.StagedBatchUpdates = ConditionsVerifier.StagedBatchUpdates(),
            val needsSameImageContinuation: Boolean = false,
        ) : BorrowedFrameEvaluation
    }

    /**
     * Checks BEFORE acquiring a borrowed Image whether the synchronous zero-copy path can run.
     * Avoids wasting an extra Image acquire/close when triggers are enabled or all events are disabled.
     */
    fun canAttemptBorrowedEvaluation(): Boolean =
        processingState.areAllTriggerEventsDisabled() &&
            !processingState.areAllEventsDisabled() &&
            !processingState.areAllScreenEventsDisabled()

    /** True when the borrowed evaluation outcome must be retried on a Bitmap from the same open Image. */
    fun requiresSameImageFallback(evaluation: BorrowedFrameEvaluation): Boolean =
        evaluation is BorrowedFrameEvaluation.NeedsFallback ||
            (evaluation is BorrowedFrameEvaluation.Matched && evaluation.needsSameImageContinuation)

    /**
     * True when a successful borrowed evaluation must retain the same open Image as a Bitmap so
     * subsequent empty-queue iterations on a static display never stall (matches, cooldowns,
     * or rate-limited conditions). Pure all-eligible NoMatch stays 100% zero-copy.
     */
    fun shouldRetainFrameForReplay(evaluation: BorrowedFrameEvaluation): Boolean =
        evaluation is BorrowedFrameEvaluation.Matched ||
            (evaluation is BorrowedFrameEvaluation.NoMatch && evaluation.needsReplayRetention)

    /**
     * Synchronously evaluates enabled screen events using batched native calls against an
     * already-bound zero-copy Image plane. NEVER dispatches actions, suspends, or mutates
     * condition-run / cache state until committed after the borrow succeeds.
     *
     * Returns [BorrowedFrameEvaluation.NeedsFallback] if a cold template requires bitmap loading,
     * or sets `needsSameImageContinuation = true` on a `keepDetecting` match whenever any
     * subsequent event has conditions (since the match's actions may enable it or outlast its cooldown).
     */
    fun evaluateBorrowedScreenEvents(frameGeneration: Long): BorrowedFrameEvaluation {
        if (processingState.areAllEventsDisabled()) {
            return BorrowedFrameEvaluation.AllEventsDisabled
        }
        processingState.snapshotPendingBroadcasts()
        if (!processingState.areAllTriggerEventsDisabled()) {
            return BorrowedFrameEvaluation.NeedsFallback
        }
        if (processingState.areAllScreenEventsDisabled()) {
            return BorrowedFrameEvaluation.NoMatch()
        }
        conditionsVerifier.setFrameGeneration(frameGeneration)
        val staged = ConditionsVerifier.StagedBatchUpdates()
        var matchedKeepDetecting: BorrowedFrameEvaluation.Matched? = null
        var sawDeferredEvent = false
        for (screenEvent in processingState.getScreenEvents()) {
            if (matchedKeepDetecting != null) {
                if (screenEvent.conditions.isNotEmpty()) {
                    return matchedKeepDetecting.copy(needsSameImageContinuation = true)
                }
                continue
            }
            if (canDispatchGesture?.invoke() == false) {
                return BorrowedFrameEvaluation.NoMatch(staged, needsReplayRetention = true)
            }
            if (!processingState.isEventEnabled(screenEvent.id)) continue
            if (screenEvent.conditions.isEmpty()) continue
            if (processingState.isCooldownRunning(screenEvent)) {
                sawDeferredEvent = true
                continue
            }

            val results = conditionsVerifier.verifyScreenConditionsBatchedSync(
                operator = screenEvent.conditionOperator,
                conditions = screenEvent.conditions,
                staged = staged,
            ) ?: return BorrowedFrameEvaluation.NeedsFallback

            if (results.fulfilled == true) {
                val match = BorrowedFrameEvaluation.Matched(
                    event = screenEvent,
                    results = results,
                    detectedAtNs = getReportSessionTimestampNs(),
                    staged = staged,
                )
                if (!screenEvent.keepDetecting) return match
                matchedKeepDetecting = match
            }
        }
        return matchedKeepDetecting ?: BorrowedFrameEvaluation.NoMatch(
            staged = staged,
            needsReplayRetention = sawDeferredEvent || staged.hadRateLimitedCondition,
        )
    }

    /** Commits staged updates and executes the matched event's actions AFTER the borrowed Image is closed. */
    suspend fun completeBorrowedFrameMatch(match: BorrowedFrameEvaluation.Matched) {
        conditionsVerifier.commitStagedUpdates(match.staged)
        val conditionResults = progressListener?.let { match.results.getAllScreenConditionsResults() }.orEmpty()
        val executed = executeEventActions(match.event, match.results, conditionResults, match.detectedAtNs)
        if (executed) {
            processingState.startCooldownIfNeeded(match.event)
            val conditionIds = match.event.conditions.map { it.id }
            processingState.invalidateConditionResults(conditionIds)
            conditionsVerifier.invalidateScreenResults(conditionIds)
        }
        actionExecutor.onScenarioLoopFinished()
    }

    /** Commits staged updates and runs loop finalization (including input unblock hook) on a miss. */
    suspend fun completeBorrowedFrameNoMatch(noMatch: BorrowedFrameEvaluation.NoMatch) {
        conditionsVerifier.commitStagedUpdates(noMatch.staged)
        actionExecutor.onScenarioLoopFinished()
    }

    /** Handles stop request when all events are disabled on the borrowed path. */
    fun handleAllEventsDisabled() {
        onStopRequested()
    }

    /** Evaluate trigger and screen events for one captured frame (always runs fresh screen detection). */
    suspend fun process(screenFrame: Bitmap) = process(screenFrame, frameGeneration = null)

    /**
     * Evaluate trigger and screen events for one captured frame.
     *
     * When [frameGeneration] matches the previous call and geometry/state were not invalidated, unchanged
     * screen recognition calls are reused while triggers, counters, cooldowns, and actions still execute normally.
     */
    suspend fun process(screenFrame: Bitmap, frameGeneration: Long?, snapshotBroadcasts: Boolean = true) {
        if (processingState.areAllEventsDisabled()) {
            onStopRequested()
            return
        }

        progressListener?.onFrameProcessingStarted()
        try {
            if (snapshotBroadcasts) processingState.snapshotPendingBroadcasts()
            if (!processingState.areAllTriggerEventsDisabled()) processTriggerEvents()
            if (canDispatchGesture?.invoke() == false) return
            if (!processingState.areAllScreenEventsDisabled()) processScreenEvents(screenFrame, frameGeneration)
            actionExecutor.onScenarioLoopFinished()
        } finally {
            progressListener?.onFrameProcessingCompleted()
        }
    }

    private suspend fun processTriggerEvents() {
        for (triggerEvent in processingState.getTriggerEvents()) {
            currentCoroutineContext().ensureActive()

            // Enabled state of the event might have changed during the loop
            if (!processingState.isEventEnabled(triggerEvent.id)) continue

            // No conditions ? This should not happen, skip this event
            if (triggerEvent.conditions.isEmpty()) continue

            progressListener?.onEventProcessingStarted(triggerEvent)
            val results = conditionsVerifier.verifyConditions(
                operator = triggerEvent.conditionOperator,
                conditions = triggerEvent.conditions,
            )
            val detectedAtNs = if (results.fulfilled == true) getReportSessionTimestampNs() else null
            val conditionResults = progressListener?.let { results.getAllTriggerConditionsResults() }.orEmpty()
            progressListener?.onEventProcessingCompleted(triggerEvent, results.fulfilled == true, conditionResults)
            if (results.fulfilled == true) {
                val executed = executeEventActions(triggerEvent, results, conditionResults, detectedAtNs)
                if (executed) processingState.invalidateConditionResults(triggerEvent.conditions.map { it.id })
            }
        }
    }

    private suspend fun processScreenEvents(screenFrame: Bitmap, frameGeneration: Long?) {
        conditionsVerifier.setFrameGeneration(frameGeneration)
        pendingScreenFrame = screenFrame
        activeScreenBitmap = null

        try {
            if (frameGeneration == null) ensureScreenBitmapBound()
            // Check all events
            for (screenEvent in processingState.getScreenEvents()) {
                if (canDispatchGesture?.invoke() == false) break

                // Enabled state of the event might have changed during the loop
                if (!processingState.isEventEnabled(screenEvent.id)) continue

                // No conditions ? This should not happen, skip this event
                if (screenEvent.conditions.isEmpty()) continue

                // Event is under cooldown, skip it
                if (processingState.isCooldownRunning(screenEvent)) continue

                progressListener?.onEventProcessingStarted(screenEvent)
                val results = conditionsVerifier.verifyConditions(
                    operator = screenEvent.conditionOperator,
                    conditions = screenEvent.conditions,
                )
                val detectedAtNs = if (results.fulfilled == true) getReportSessionTimestampNs() else null
                val conditionResults = progressListener?.let { results.getAllScreenConditionsResults() }.orEmpty()
                progressListener?.onEventProcessingCompleted(screenEvent, results.fulfilled == true, conditionResults)
                if (results.fulfilled == true) {
                    val executed = executeEventActions(screenEvent, results, conditionResults, detectedAtNs)
                    if (!executed) break
                    processingState.startCooldownIfNeeded(screenEvent)
                    val conditionIds = screenEvent.conditions.map { it.id }
                    processingState.invalidateConditionResults(conditionIds)
                    conditionsVerifier.invalidateScreenResults(conditionIds)
                    if (!screenEvent.keepDetecting) break
                }

                // Stop processing if requested without forcing a scheduler queue round-trip.
                currentCoroutineContext().ensureActive()
            }
        } finally {
            val boundFrame = activeScreenBitmap
            activeScreenBitmap = null
            pendingScreenFrame = null
            // Release the frame only if native detection actually bound it.
            if (boundFrame != null) imageDetector.releaseScreenBitmap(boundFrame)
        }
    }

    private suspend fun executeEventActions(
        event: Event,
        results: ConditionsResults,
        conditionResults: List<ProcessedConditionResult>,
        detectedAtNs: Long?,
    ): Boolean {
        val listener = progressListener ?: return actionExecutor.executeActions(event, results)
        var completedActionCount = 0
        val failedActions = mutableListOf<Int>()
        var completed = false
        try {
            completed = actionExecutor.executeActions(event, results, failedActions::add) { completedActionCount++ }
            return completed
        } finally {
            val timing = detectedAtNs?.let(::completeOccurrenceTiming)
            if (completed) {
                listener.onEventActionsExecuted(event, conditionResults, timing, failedActions)
            } else {
                listener.onEventActionsInterrupted(event, conditionResults, timing, completedActionCount, failedActions)
            }
        }
    }

    private fun getReportSessionTimestampNs(): Long? =
        reportSessionStartNs?.let { sessionStartNs ->
            (elapsedRealtimeNanos() - sessionStartNs).coerceAtLeast(0L)
        }

    private fun completeOccurrenceTiming(detectedAtNs: Long): EventOccurrenceTiming =
        EventOccurrenceTiming(
            detectedAtNs = detectedAtNs,
            actionsCompletedAtNs = getReportSessionTimestampNs()?.coerceAtLeast(detectedAtNs) ?: detectedAtNs,
        )
}
