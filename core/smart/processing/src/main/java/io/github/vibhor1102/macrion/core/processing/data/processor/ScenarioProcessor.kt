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
import io.github.vibhor1102.macrion.core.processing.data.processor.reactive.CompiledScenarioGraph
import io.github.vibhor1102.macrion.core.processing.data.processor.reactive.ProcessOutcome
import io.github.vibhor1102.macrion.core.processing.data.processor.reactive.ReactiveSchedulerState
import io.github.vibhor1102.macrion.core.processing.data.processor.reactive.getBit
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
    private val enableReactiveScheduler: Boolean = false,
    private val onReactiveSignal: (() -> Unit)? = null,
) {

    /** Compiled scenario dataflow plan providing canonical CSE slot sharing + cost-ordered schedules. */
    private val compiledPlan: CompiledScenarioPlan = CompiledScenarioPlan.compile(
        events = triggerEvents + screenEvents,
        scalingManager = scalingManager,
        supportsPreparedCache = imageDetector.supportsPreparedTemplateCache(),
    )

    @VisibleForTesting
    internal val reactiveState: ReactiveSchedulerState? = if (enableReactiveScheduler) {
        val sortedScreenEvents = screenEvents.sortedBy { it.priority }
        ReactiveSchedulerState(
            CompiledScenarioGraph(
                triggerEvents = triggerEvents,
                screenEvents = sortedScreenEvents,
                counters = counters,
            )
        )
    } else null

    /** Handle the processing state of the scenario. */
    @VisibleForTesting internal val processingState: ProcessingState = ProcessingState(
        screenEvents = screenEvents,
        triggerEvents = triggerEvents,
        counters = counters,
        progressListener = progressListener,
        elapsedTimeMs = elapsedRealtimeMs,
        onCounterChangedCallback = reactiveState?.let { state -> { name -> state.onCounterChanged(name) } },
        onBroadcastReceivedCallback = onReactiveSignal,
        onEventEnabledCallback = reactiveState?.let { state -> { event -> state.onEventEnabled(event) } },
        onEventDisabledCallback = reactiveState?.let { state -> { event -> state.onEventDisabled(event) } },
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
        elapsedRealtimeMs = elapsedRealtimeMs,
        elapsedRealtimeNanos = elapsedRealtimeNanos,
    ).also { it.attachCompiledPlan(compiledPlan) }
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
        elapsedRealtimeMs = elapsedRealtimeMs,
    )

    fun onScenarioStart(context: Context) {
        conditionsVerifier.clearScreenResults()
        conditionsVerifier.clearBatchHandles()
        imageDetector.clearPreparedTemplates()
        imageDetector.clearScreenTileGrid()
        compiledPlan.clearAll()
        reactiveState?.resetFromInitialState()
        processingState.onProcessingStarted(context)
    }

    fun onScenarioEnd() {
        conditionsVerifier.clearScreenResults()
        conditionsVerifier.clearBatchHandles()
        imageDetector.clearPreparedTemplates()
        imageDetector.clearScreenTileGrid()
        compiledPlan.clearAll()
        processingState.onProcessingStopped()
    }

    fun onCaptureGeometryChanged() {
        conditionsVerifier.clearScreenResults()
        conditionsVerifier.clearBatchHandles()
        imageDetector.clearPreparedTemplates()
        imageDetector.clearScreenTileGrid()
        compiledPlan.clearAll()
        processingState.clearScreenConditionResults()
        reactiveState?.onGeometryChanged()
    }

    /** Controls experimental compiled CSE + cost-ordered evaluation (mirrors [ConditionsVerifier]). */
    internal var experimentalCompiledDataflowEnabled: Boolean
        get() = conditionsVerifier.experimentalCompiledDataflowEnabled
        set(value) { conditionsVerifier.experimentalCompiledDataflowEnabled = value }

    /** Outcome of a strictly synchronous, non-suspending zero-copy borrowed-Image evaluation pass. */
    sealed interface BorrowedFrameEvaluation {
        data class NoMatch(val nextWakeupNs: Long? = null, val mustRepeatImmediately: Boolean = true) : BorrowedFrameEvaluation
        data object NeedsFallback : BorrowedFrameEvaluation
        data class Matched(
            val event: Event,
            val results: ConditionsResults,
            val detectedAtNs: Long?,
            val isTrigger: Boolean,
            val reactiveSlot: Int = -1,
        ) : BorrowedFrameEvaluation
    }

    /**
     * Unified synchronous, zero-suspension evaluation pass against an already-bound zero-copy
     * direct Image plane. NEVER dispatches actions or suspends.
     *
     * Handles BOTH reactive trigger events (via dense bitsets) AND screen events (via canonical
     * CSE + cost-ordered batched JNI + native on-plane dirty-tile halo cache).
     * Stops on the first matched event so Image.close() always finishes BEFORE any action runs.
     */
    fun evaluateBorrowedFrame(frameGeneration: Long): BorrowedFrameEvaluation {
        if (processingState.areAllEventsDisabled()) {
            return BorrowedFrameEvaluation.NoMatch(nextWakeupNs = Long.MAX_VALUE, mustRepeatImmediately = false)
        }

        val reactive = reactiveState
        processingState.snapshotPendingBroadcasts()
        val nowMs = elapsedRealtimeMs()
        if (reactive != null) {
            reactive.onBroadcastSnapshot(processingState.getSnapshotBroadcastActions())
            reactive.markExpiredTimersDirty(processingState.timersState, nowMs)
        }

        fun hasExpiredTimerWithoutConsuming(triggerEvent: TriggerEvent): Boolean =
            triggerEvent.conditions.any { cond ->
                cond is io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition.OnTimerReached &&
                    (processingState.timersState.getTimerEndMs(cond.id)?.let { nowMs > it } == true)
            }

        // 1. Evaluate triggers synchronously without bailing out to a Bitmap copy!
        if (!processingState.areAllTriggerEventsDisabled()) {
            if (reactive != null) {
                val graph = reactive.graph
                for (slot in 0 until graph.triggerCount) {
                    if (!reactive.shouldEvaluateTrigger(slot)) continue
                    val triggerEvent = graph.triggerEvents[slot]
                    if (triggerEvent.conditions.isEmpty()) {
                        reactive.recordTriggerEvaluated(slot, fulfilled = false)
                        continue
                    }
                    // Never consume/reschedule one-shot or repeating timers during the borrowed probe.
                    if (hasExpiredTimerWithoutConsuming(triggerEvent)) {
                        processingState.preserveBroadcastSnapshotForFallback()
                        return BorrowedFrameEvaluation.NeedsFallback
                    }
                    val results = conditionsVerifier.verifyTriggerConditionsSync(
                        operator = triggerEvent.conditionOperator,
                        conditions = triggerEvent.conditions,
                        verificationStartedAtMs = nowMs,
                    ) ?: run {
                        processingState.preserveBroadcastSnapshotForFallback()
                        return BorrowedFrameEvaluation.NeedsFallback
                    }
                    if (results.fulfilled == true) {
                        // Continue on the owned bitmap path so recurring triggers never starve
                        // subsequent triggers or screen events.
                        processingState.preserveBroadcastSnapshotForFallback()
                        return BorrowedFrameEvaluation.NeedsFallback
                    }
                    reactive.recordTriggerEvaluated(slot, fulfilled = false)
                }
            } else {
                for (triggerEvent in processingState.getTriggerEvents()) {
                    if (!processingState.isEventEnabled(triggerEvent.id)) continue
                    if (triggerEvent.conditions.isEmpty()) continue
                    if (hasExpiredTimerWithoutConsuming(triggerEvent)) {
                        processingState.preserveBroadcastSnapshotForFallback()
                        return BorrowedFrameEvaluation.NeedsFallback
                    }
                    val results = conditionsVerifier.verifyTriggerConditionsSync(
                        operator = triggerEvent.conditionOperator,
                        conditions = triggerEvent.conditions,
                        verificationStartedAtMs = nowMs,
                    ) ?: run {
                        processingState.preserveBroadcastSnapshotForFallback()
                        return BorrowedFrameEvaluation.NeedsFallback
                    }
                    if (results.fulfilled == true) {
                        processingState.preserveBroadcastSnapshotForFallback()
                        return BorrowedFrameEvaluation.NeedsFallback
                    }
                }
            }
        }

        if (canDispatchGesture?.invoke() == false) {
            return BorrowedFrameEvaluation.NoMatch(mustRepeatImmediately = true)
        }

        // 2. Evaluate screen events using canonical CSE + cost-ordered batched JNI on the borrowed plane.
        if (!processingState.areAllScreenEventsDisabled()) {
            conditionsVerifier.setFrameGeneration(frameGeneration)
            reactive?.beginScreenPass()
            reactive?.onFrameGeneration(frameGeneration)

            if (reactive != null) {
                val graph = reactive.graph
                for (slot in 0 until graph.screenCount) {
                    if (canDispatchGesture?.invoke() == false) {
                        reactive.recordScreenAborted()
                        return BorrowedFrameEvaluation.NoMatch(mustRepeatImmediately = true)
                    }
                    val screenEvent = graph.screenEvents[slot]
                    if (!getBit(reactive.enabledScreenBits, slot) || screenEvent.conditions.isEmpty()) continue
                    if (processingState.isCooldownRunning(screenEvent)) continue
                    if (reactive.canSkipCachedScreenEvent(slot, frameGeneration)) continue

                    val results = conditionsVerifier.verifyScreenConditionsBatchedSync(
                        operator = screenEvent.conditionOperator,
                        conditions = screenEvent.conditions,
                        eventPlan = compiledPlan.eventPlan(screenEvent.id),
                    ) ?: run {
                        processingState.preserveBroadcastSnapshotForFallback()
                        return BorrowedFrameEvaluation.NeedsFallback
                    }

                    if (results.fulfilled == true) {
                        if (screenEvent.keepDetecting) {
                            // Owned bitmap path preserves full keepDetecting continuation across actions.
                            processingState.preserveBroadcastSnapshotForFallback()
                            return BorrowedFrameEvaluation.NeedsFallback
                        }
                        return BorrowedFrameEvaluation.Matched(
                            event = screenEvent,
                            results = results,
                            detectedAtNs = getReportSessionTimestampNs(),
                            isTrigger = false,
                            reactiveSlot = slot,
                        )
                    }
                    reactive.recordScreenEvaluatedUnfulfilled(
                        slot = slot,
                        cachedGenerationActive = true,
                        hadIneligibleCondition = conditionsVerifier.lastVerificationHadIneligibleCondition,
                    )
                }
            } else {
                for (screenEvent in processingState.getScreenEvents()) {
                    if (canDispatchGesture?.invoke() == false) {
                        return BorrowedFrameEvaluation.NoMatch(mustRepeatImmediately = true)
                    }
                    if (!processingState.isEventEnabled(screenEvent.id)) continue
                    if (screenEvent.conditions.isEmpty()) continue
                    if (processingState.isCooldownRunning(screenEvent)) continue

                    val results = conditionsVerifier.verifyScreenConditionsBatchedSync(
                        operator = screenEvent.conditionOperator,
                        conditions = screenEvent.conditions,
                        eventPlan = compiledPlan.eventPlan(screenEvent.id),
                    ) ?: run {
                        processingState.preserveBroadcastSnapshotForFallback()
                        return BorrowedFrameEvaluation.NeedsFallback
                    }

                    if (results.fulfilled == true) {
                        if (screenEvent.keepDetecting) {
                            processingState.preserveBroadcastSnapshotForFallback()
                            return BorrowedFrameEvaluation.NeedsFallback
                        }
                        return BorrowedFrameEvaluation.Matched(
                            event = screenEvent,
                            results = results,
                            detectedAtNs = getReportSessionTimestampNs(),
                            isTrigger = false,
                        )
                    }
                }
            }
        }

        if (reactive != null) {
            val wakeup = reactive.computeNextWakeup(
                frameGeneration = frameGeneration,
                nowMs = elapsedRealtimeMs(),
                nowNs = elapsedRealtimeNanos(),
                timersState = processingState.timersState,
                cooldownsState = processingState.cooldownState,
                limitersState = processingState.conditionLimitersState,
                nextUnblockTimeMs = actionExecutor.nextUnblockTimeMs(),
            )
            return BorrowedFrameEvaluation.NoMatch(
                nextWakeupNs = wakeup.nextWakeupNs,
                mustRepeatImmediately = wakeup.mustRepeatImmediately,
            )
        }
        return BorrowedFrameEvaluation.NoMatch(mustRepeatImmediately = true)
    }

    /** Backwards-compatible alias for [evaluateBorrowedFrame]. */
    fun evaluateBorrowedScreenEvents(frameGeneration: Long): BorrowedFrameEvaluation =
        evaluateBorrowedFrame(frameGeneration)

    /**
     * Executes the matched trigger or screen event's actions STRICTLY AFTER the borrowed Image
     * has been closed and released.
     */
    suspend fun completeBorrowedFrameMatch(match: BorrowedFrameEvaluation.Matched) {
        val reactive = reactiveState
        if (match.isTrigger) {
            val triggerEvent = match.event as TriggerEvent
            val conditionResults = progressListener?.let { match.results.getAllTriggerConditionsResults() }.orEmpty()
            val executed = executeEventActions(triggerEvent, match.results, conditionResults, match.detectedAtNs)
            if (executed) {
                val ids = reactive?.graph?.triggerConditionIds?.getOrNull(match.reactiveSlot)
                    ?: triggerEvent.conditions.map { it.id }
                processingState.invalidateConditionResults(ids)
            }
            if (reactive != null && match.reactiveSlot >= 0) {
                reactive.recordTriggerEvaluated(match.reactiveSlot, fulfilled = true)
            }
        } else {
            val screenEvent = match.event as ScreenEvent
            val conditionResults = progressListener?.let { match.results.getAllScreenConditionsResults() }.orEmpty()
            val executed = executeEventActions(screenEvent, match.results, conditionResults, match.detectedAtNs)
            if (reactive != null && match.reactiveSlot >= 0) {
                reactive.recordScreenFired(match.reactiveSlot, executed = executed, cooldownMs = screenEvent.cooldownMs)
            }
            if (executed) {
                processingState.startCooldownIfNeeded(screenEvent)
                val conditionIds = reactive?.graph?.screenConditionIds?.getOrNull(match.reactiveSlot)
                    ?: compiledPlan.eventPlan(screenEvent.id)?.conditionIds
                    ?: screenEvent.conditions.map { it.id }
                processingState.invalidateConditionResults(conditionIds)
                conditionsVerifier.invalidateScreenResults(conditionIds)
                reactive?.markScreenConditionIdsInvalidated(conditionIds)
            }
        }
        actionExecutor.onScenarioLoopFinished()
    }

    /** Evaluate trigger and screen events for one captured frame (always runs fresh screen detection). */
    suspend fun process(screenFrame: Bitmap) = process(screenFrame, frameGeneration = null)

    /**
     * Evaluate trigger and screen events for one captured frame.
     *
     * When [frameGeneration] matches the previous call and geometry/state were not invalidated, unchanged
     * screen recognition calls are reused while triggers, counters, cooldowns, and actions still execute normally.
     */
    suspend fun process(screenFrame: Bitmap, frameGeneration: Long?) {
        processWithOutcome(screenFrame, frameGeneration)
    }

    /**
     * Evaluate one pass and return a [ProcessOutcome] indicating whether immediate repetition is
     * required or when the scheduler may safely wake up next.
     */
    suspend fun processWithOutcome(screenFrame: Bitmap, frameGeneration: Long?): ProcessOutcome {
        if (processingState.areAllEventsDisabled()) {
            onStopRequested()
            return ProcessOutcome.INDEFINITE_IDLE
        }

        val reactive = reactiveState
        if (reactive == null) {
            progressListener?.onFrameProcessingStarted()
            try {
                processingState.snapshotPendingBroadcasts()
                if (!processingState.areAllTriggerEventsDisabled()) processTriggerEvents()
                if (canDispatchGesture?.invoke() == false) return ProcessOutcome.IMMEDIATE
                if (!processingState.areAllScreenEventsDisabled()) processScreenEvents(screenFrame, frameGeneration)
                actionExecutor.onScenarioLoopFinished()
            } finally {
                progressListener?.onFrameProcessingCompleted()
            }
            return ProcessOutcome.IMMEDIATE
        }

        var evaluatedTriggers = 0
        var skippedTriggers = 0
        var evaluatedScreenEvents = 0
        var skippedScreenEvents = 0
        var gestureBlocked = false

        progressListener?.onFrameProcessingStarted()
        try {
            processingState.snapshotPendingBroadcasts()
            reactive.onBroadcastSnapshot(processingState.getSnapshotBroadcastActions())
            reactive.markExpiredTimersDirty(processingState.timersState, elapsedRealtimeMs())

            if (!processingState.areAllTriggerEventsDisabled()) {
                val (eval, skip) = processTriggerEventsReactive(reactive)
                evaluatedTriggers = eval
                skippedTriggers = skip
            } else {
                skippedTriggers = reactive.graph.triggerCount
            }

            if (canDispatchGesture?.invoke() == false) {
                gestureBlocked = true
                return ProcessOutcome.IMMEDIATE.copy(
                    evaluatedTriggers = evaluatedTriggers,
                    skippedTriggers = skippedTriggers,
                )
            }

            if (!processingState.areAllScreenEventsDisabled()) {
                val (eval, skip) = processScreenEventsReactive(reactive, screenFrame, frameGeneration)
                evaluatedScreenEvents = eval
                skippedScreenEvents = skip
            } else {
                skippedScreenEvents = reactive.graph.screenCount
            }

            actionExecutor.onScenarioLoopFinished()
        } finally {
            progressListener?.onFrameProcessingCompleted()
        }

        if (gestureBlocked) return ProcessOutcome.IMMEDIATE
        return reactive.computeNextWakeup(
            frameGeneration = frameGeneration,
            nowMs = elapsedRealtimeMs(),
            nowNs = elapsedRealtimeNanos(),
            timersState = processingState.timersState,
            cooldownsState = processingState.cooldownState,
            limitersState = processingState.conditionLimitersState,
            nextUnblockTimeMs = actionExecutor.nextUnblockTimeMs(),
        ).copy(
            evaluatedTriggers = evaluatedTriggers,
            evaluatedScreenEvents = evaluatedScreenEvents,
            skippedTriggers = skippedTriggers,
            skippedScreenEvents = skippedScreenEvents,
        )
    }

    private suspend fun processTriggerEventsReactive(reactive: ReactiveSchedulerState): Pair<Int, Int> {
        var evaluated = 0
        var skipped = 0
        val graph = reactive.graph
        for (slot in 0 until graph.triggerCount) {
            currentCoroutineContext().ensureActive()
            if (!reactive.shouldEvaluateTrigger(slot)) {
                skipped++
                continue
            }
            val triggerEvent = graph.triggerEvents[slot]
            if (triggerEvent.conditions.isEmpty()) {
                reactive.recordTriggerEvaluated(slot, fulfilled = false)
                skipped++
                continue
            }

            evaluated++
            progressListener?.onEventProcessingStarted(triggerEvent)
            val results = conditionsVerifier.verifyConditions(
                operator = triggerEvent.conditionOperator,
                conditions = triggerEvent.conditions,
            )
            val fulfilled = results.fulfilled == true
            val detectedAtNs = if (fulfilled) getReportSessionTimestampNs() else null
            val conditionResults = progressListener?.let { results.getAllTriggerConditionsResults() }.orEmpty()
            progressListener?.onEventProcessingCompleted(triggerEvent, fulfilled, conditionResults)
            if (fulfilled) {
                val executed = executeEventActions(triggerEvent, results, conditionResults, detectedAtNs)
                if (executed) {
                    processingState.invalidateConditionResults(graph.triggerConditionIds[slot])
                }
            }
            reactive.recordTriggerEvaluated(slot, fulfilled = fulfilled)
        }
        return evaluated to skipped
    }

    private suspend fun processScreenEventsReactive(
        reactive: ReactiveSchedulerState,
        screenFrame: Bitmap,
        frameGeneration: Long?,
    ): Pair<Int, Int> {
        var evaluated = 0
        var skipped = 0
        val graph = reactive.graph

        reactive.beginScreenPass()
        reactive.onFrameGeneration(frameGeneration)
        conditionsVerifier.setFrameGeneration(frameGeneration)
        pendingScreenFrame = screenFrame
        activeScreenBitmap = null

        try {
            if (frameGeneration == null) ensureScreenBitmapBound()
            for (slot in 0 until graph.screenCount) {
                if (canDispatchGesture?.invoke() == false) {
                    reactive.recordScreenAborted()
                    break
                }

                val screenEvent = graph.screenEvents[slot]
                if (!getBit(reactive.enabledScreenBits, slot) || screenEvent.conditions.isEmpty()) {
                    skipped++
                    continue
                }
                if (processingState.isCooldownRunning(screenEvent)) {
                    skipped++
                    continue
                }
                if (reactive.canSkipCachedScreenEvent(slot, frameGeneration)) {
                    skipped++
                    continue
                }

                evaluated++
                progressListener?.onEventProcessingStarted(screenEvent)
                val results = conditionsVerifier.verifyConditions(
                    operator = screenEvent.conditionOperator,
                    conditions = screenEvent.conditions,
                    eventPlan = compiledPlan.eventPlan(screenEvent.id),
                )
                val fulfilled = results.fulfilled == true
                val hadIneligible = conditionsVerifier.lastVerificationHadIneligibleCondition
                val detectedAtNs = if (fulfilled) getReportSessionTimestampNs() else null
                val conditionResults = progressListener?.let { results.getAllScreenConditionsResults() }.orEmpty()
                progressListener?.onEventProcessingCompleted(screenEvent, fulfilled, conditionResults)
                if (fulfilled) {
                    val executed = executeEventActions(screenEvent, results, conditionResults, detectedAtNs)
                    reactive.recordScreenFired(slot, executed = executed, cooldownMs = screenEvent.cooldownMs)
                    if (!executed) break
                    processingState.startCooldownIfNeeded(screenEvent)
                    val conditionIds = graph.screenConditionIds[slot]
                    processingState.invalidateConditionResults(conditionIds)
                    conditionsVerifier.invalidateScreenResults(conditionIds)
                    reactive.markScreenConditionIdsInvalidated(conditionIds)
                    if (!screenEvent.keepDetecting) break
                } else {
                    reactive.recordScreenEvaluatedUnfulfilled(
                        slot = slot,
                        cachedGenerationActive = frameGeneration != null,
                        hadIneligibleCondition = hadIneligible,
                    )
                }

                currentCoroutineContext().ensureActive()
            }
        } finally {
            val boundFrame = activeScreenBitmap
            activeScreenBitmap = null
            pendingScreenFrame = null
            if (boundFrame != null) imageDetector.releaseScreenBitmap(boundFrame)
        }
        return evaluated to skipped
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
                    eventPlan = compiledPlan.eventPlan(screenEvent.id),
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
