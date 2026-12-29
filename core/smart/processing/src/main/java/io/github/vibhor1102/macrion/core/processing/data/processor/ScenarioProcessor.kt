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
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
    private val elapsedRealtimeNanos: () -> Long = SystemClock::elapsedRealtimeNanos,
    private val canDispatchGesture: (() -> Boolean)? = null,
    canDispatchFixedGesture: (() -> Boolean)? = null,
    private val demandDrivenMode: DemandDrivenMode = DemandDrivenMode.BASELINE,
    private val onReactiveSignal: (() -> Unit)? = null,
) {

    /** Compiled consumer-aware contracts (non-null when [demandDrivenMode] != BASELINE). */
    internal val demandDrivenContracts: DemandDrivenContracts? =
        if (demandDrivenMode != DemandDrivenMode.BASELINE) {
            DemandDrivenContractCompiler.compile(
                screenEvents = screenEvents,
                triggerEvents = triggerEvents,
                hasObservableListener = progressListener != null || debugReportTimingListener != null,
            )
        } else null

    /** Single unified observation cache across duplicate & threshold-compatible queries within a frame. */
    private val observationCache: VisualObservationCache? =
        if (demandDrivenMode != DemandDrivenMode.BASELINE) VisualObservationCache() else null

    /** Compiled reactive trigger/screen dependency graph & scheduler (non-null when demand-driven). */
    private val compiledGraph: io.github.vibhor1102.macrion.core.processing.data.processor.reactive.CompiledScenarioGraph? =
        if (demandDrivenMode != DemandDrivenMode.BASELINE) {
            io.github.vibhor1102.macrion.core.processing.data.processor.reactive.CompiledScenarioGraph(
                triggerEvents = triggerEvents,
                screenEvents = screenEvents,
                counters = counters,
            )
        } else null

    /** Outcome of a single processing iteration for the deadline/signal wakeup loop. */
    internal data class ProcessOutcome(
        val nextWakeupNs: Long = Long.MAX_VALUE,
        val mustRepeatImmediately: Boolean = false,
    )

    /** Result of a synchronous borrowed-frame screen evaluation pass (Image closed before actions run). */
    internal sealed interface BorrowedFrameEvaluation {
        data object NeedsFallback : BorrowedFrameEvaluation
        data object AllEventsDisabled : BorrowedFrameEvaluation
        data class NoMatch(
            val staged: ConditionsVerifier.StagedBatchUpdates = ConditionsVerifier.StagedBatchUpdates(),
            val needsReplayRetention: Boolean = false,
            val mustRepeatImmediately: Boolean = false,
        ) : BorrowedFrameEvaluation
        data class Matched(
            val event: ScreenEvent,
            val results: ConditionsResults,
            val detectedAtNs: Long?,
            val staged: ConditionsVerifier.StagedBatchUpdates,
            val needsSameImageContinuation: Boolean = false,
        ) : BorrowedFrameEvaluation
    }

    /** Handle the processing state of the scenario. */
    @VisibleForTesting internal val processingState: ProcessingState = ProcessingState(
        screenEvents = screenEvents,
        triggerEvents = triggerEvents,
        counters = counters,
        progressListener = progressListener,
        elapsedTimeMs = elapsedRealtimeMs,
        onBroadcastReceivedCallback = onReactiveSignal,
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
        observationCache = observationCache,
        contracts = demandDrivenContracts,
        elapsedRealtimeMs = elapsedRealtimeMs,
        elapsedRealtimeNanos = elapsedRealtimeNanos,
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
        imageDetector.setOhpcSearchMode(demandDrivenMode.ohpcModeCode)
        imageDetector.setSelectiveRoiTrackingEnabled(demandDrivenMode != DemandDrivenMode.BASELINE)
        imageDetector.resetSelectiveRoiTracker()
        processingState.onProcessingStarted(context)
    }

    fun onScenarioEnd() {
        conditionsVerifier.clearScreenResults()
        conditionsVerifier.clearBatchHandles()
        imageDetector.clearPreparedTemplates()
        imageDetector.resetSelectiveRoiTracker()
        processingState.onProcessingStopped()
    }

    fun onCaptureGeometryChanged() {
        conditionsVerifier.clearScreenResults()
        conditionsVerifier.clearBatchHandles()
        imageDetector.clearPreparedTemplates()
        imageDetector.resetSelectiveRoiTracker()
        processingState.clearScreenConditionResults()
    }

    /** True when the synchronous zero-copy borrowed-frame path can safely evaluate this iteration. */
    fun canAttemptBorrowedEvaluation(): Boolean =
        demandDrivenMode != DemandDrivenMode.BASELINE &&
            progressListener == null &&
            debugReportTimingListener == null &&
            processingState.areAllTriggerEventsDisabled()

    fun requiresSameImageFallback(evaluation: BorrowedFrameEvaluation): Boolean =
        evaluation is BorrowedFrameEvaluation.NeedsFallback ||
            (evaluation is BorrowedFrameEvaluation.Matched && evaluation.needsSameImageContinuation)

    fun shouldRetainFrameForReplay(evaluation: BorrowedFrameEvaluation): Boolean =
        evaluation is BorrowedFrameEvaluation.NoMatch && evaluation.needsReplayRetention

    /** Synchronously evaluate screen events on an already-bound direct RGBA Image plane. */
    fun evaluateBorrowedScreenEvents(frameGeneration: Long): BorrowedFrameEvaluation {
        processingState.snapshotPendingBroadcasts()
        if (processingState.areAllEventsDisabled()) {
            return BorrowedFrameEvaluation.AllEventsDisabled
        }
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

    suspend fun completeBorrowedFrameMatch(match: BorrowedFrameEvaluation.Matched) {
        conditionsVerifier.commitStagedUpdates(match.staged)
        val conditionResults = progressListener?.let { match.results.getAllScreenConditionsResults() }.orEmpty()
        val executed = executeEventActions(match.event, match.results, conditionResults, match.detectedAtNs)
        if (executed) {
            processingState.startCooldownIfNeeded(match.event)
            val conditionIds = match.event.conditions.map { it.id }
            processingState.invalidateConditionResults(conditionIds)
            conditionsVerifier.invalidateScreenResults(
                conditionIds = conditionIds,
                clearObservationCache = match.event.actions.isNotEmpty(),
            )
        }
        actionExecutor.onScenarioLoopFinished()
    }

    suspend fun completeBorrowedFrameNoMatch(noMatch: BorrowedFrameEvaluation.NoMatch) {
        conditionsVerifier.commitStagedUpdates(noMatch.staged)
        actionExecutor.onScenarioLoopFinished()
    }

    fun handleAllEventsDisabled() {
        onStopRequested()
    }

    /** Compute the earliest monotonic nanosecond wakeup deadline (timer, cooldown, or rate limiter) when idle. */
    fun computeNextWakeupNs(): Long {
        if (compiledGraph == null) return Long.MAX_VALUE
        val nowMs = elapsedRealtimeMs()
        val nowNs = elapsedRealtimeNanos()
        var minWakeupNs = Long.MAX_VALUE
        processingState.timersState.getEarliestTimerEndMs()?.let { endMs ->
            val deltaMs = (endMs + 1L) - nowMs
            val candidateNs = if (deltaMs <= 0L) nowNs
                else if (Long.MAX_VALUE - deltaMs * 1_000_000L < nowNs) Long.MAX_VALUE
                else nowNs + deltaMs * 1_000_000L
            if (candidateNs < minWakeupNs) minWakeupNs = candidateNs
        }
        for (event in processingState.getScreenEvents()) {
            if (!processingState.isEventEnabled(event.id)) continue
            processingState.cooldownState.getActiveCooldownEndMs(event)?.let { endMs ->
                val deltaMs = endMs - nowMs
                val candidateNs = if (deltaMs <= 0L) nowNs
                    else if (Long.MAX_VALUE - deltaMs * 1_000_000L < nowNs) Long.MAX_VALUE
                    else nowNs + deltaMs * 1_000_000L
                if (candidateNs < minWakeupNs) minWakeupNs = candidateNs
            }
            for (condition in event.conditions) {
                processingState.conditionLimitersState.getNextEligibleNs(
                    conditionId = condition.id,
                    computeRate = condition.computeRate,
                    currentTsNs = nowNs,
                )?.let { eligibleNs ->
                    if (eligibleNs < minWakeupNs) minWakeupNs = eligibleNs
                }
            }
        }
        return minWakeupNs
    }

    /** Evaluate trigger and screen events for one captured frame (always runs fresh screen detection). */
    suspend fun process(screenFrame: Bitmap) = process(screenFrame, frameGeneration = null)

    /**
     * Evaluate trigger and screen events for one captured frame and return the next deadline outcome.
     */
    suspend fun processWithOutcome(
        screenFrame: Bitmap,
        frameGeneration: Long?,
        snapshotBroadcasts: Boolean = true,
    ): ProcessOutcome {
        process(screenFrame, frameGeneration, snapshotBroadcasts)
        return ProcessOutcome(
            nextWakeupNs = if (compiledGraph != null) computeNextWakeupNs() else Long.MAX_VALUE,
            mustRepeatImmediately = false,
        )
    }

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
                    conditionsVerifier.invalidateScreenResults(
                        conditionIds = conditionIds,
                        clearObservationCache = screenEvent.actions.isNotEmpty(),
                    )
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
