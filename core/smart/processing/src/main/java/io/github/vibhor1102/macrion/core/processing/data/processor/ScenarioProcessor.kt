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
import io.github.vibhor1102.macrion.core.display.recorder.FrameTileGrid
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
    private val scalingManager = scalingManager
    private var pendingScreenFrame: Bitmap? = null
    private var pendingTileGrid: FrameTileGrid? = null

    private fun ensureScreenBitmapBound() {
        val frame = pendingScreenFrame ?: return
        if (activeScreenBitmap === frame) return
        val grid = pendingTileGrid
        if (grid != null) {
            imageDetector.setScreenTileGrid(
                frameGen = grid.frameGeneration,
                epoch = grid.epoch,
                width = grid.width,
                height = grid.height,
                gridW = grid.gridW,
                gridH = grid.gridH,
                frameMaxVersion = grid.frameMaxVersion,
                rowMaxVersion = grid.copyRowMaxVersion(),
                tileVersion = grid.copyTileVersion(),
            )
        } else {
            imageDetector.clearScreenTileGrid()
        }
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

    private var compiledPlan: CompiledScenarioPlan? = null

    /** Controls experimental compiled CSE + cost-ordered evaluation (false = exact baseline). */
    var experimentalCompiledDataflowEnabled: Boolean
        get() = conditionsVerifier.experimentalCompiledDataflowEnabled
        set(value) {
            conditionsVerifier.experimentalCompiledDataflowEnabled = value
        }

    private fun rebuildCompiledPlan() {
        val allEvents = ArrayList<Event>(
            processingState.getScreenEvents().size + processingState.getTriggerEvents().size
        ).apply {
            addAll(processingState.getTriggerEvents())
            addAll(processingState.getScreenEvents())
        }
        val plan = CompiledScenarioPlan.compile(
            events = allEvents,
            scalingManager = scalingManager,
            supportsPreparedCache = imageDetector.supportsPreparedTemplateCache(),
        )
        compiledPlan = plan
        conditionsVerifier.attachCompiledPlan(plan)
    }

    fun onScenarioStart(context: Context) {
        conditionsVerifier.clearScreenResults()
        imageDetector.clearPreparedTemplates()
        rebuildCompiledPlan()
        processingState.onProcessingStarted(context)
    }

    fun onScenarioEnd() {
        conditionsVerifier.clearScreenResults()
        conditionsVerifier.attachCompiledPlan(null)
        compiledPlan = null
        imageDetector.clearPreparedTemplates()
        processingState.onProcessingStopped()
    }

    fun onCaptureGeometryChanged() {
        conditionsVerifier.clearScreenResults()
        imageDetector.clearPreparedTemplates()
        rebuildCompiledPlan()
        processingState.clearScreenConditionResults()
    }

    /** Evaluate trigger and screen events for one captured frame (always runs fresh screen detection). */
    suspend fun process(screenFrame: Bitmap) = process(screenFrame, frameGeneration = null, tileGrid = null)

    /**
     * Evaluate trigger and screen events for one captured frame.
     *
     * When [frameGeneration] matches the previous call and geometry/state were not invalidated, unchanged
     * screen recognition calls are reused while triggers, counters, cooldowns, and actions still execute normally.
     * When an immutable [tileGrid] snapshot is also provided, per-condition dirty-tile reuse skips re-evaluating
     * unchanged ROIs across frames.
     */
    suspend fun process(
        screenFrame: Bitmap,
        frameGeneration: Long?,
        tileGrid: FrameTileGrid? = null,
    ) {
        if (processingState.areAllEventsDisabled()) {
            onStopRequested()
            return
        }

        progressListener?.onFrameProcessingStarted()
        try {
            processingState.snapshotPendingBroadcasts()
            if (!processingState.areAllTriggerEventsDisabled()) processTriggerEvents()
            if (canDispatchGesture?.invoke() == false) return
            if (!processingState.areAllScreenEventsDisabled()) processScreenEvents(screenFrame, frameGeneration, tileGrid)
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
            val eventPlan = compiledPlan?.eventPlan(triggerEvent.id)
            val results = conditionsVerifier.verifyConditions(
                operator = triggerEvent.conditionOperator,
                conditions = triggerEvent.conditions,
                eventPlan = eventPlan,
            )
            val detectedAtNs = if (results.fulfilled == true) getReportSessionTimestampNs() else null
            val conditionResults = progressListener?.let { results.getAllTriggerConditionsResults() }.orEmpty()
            progressListener?.onEventProcessingCompleted(triggerEvent, results.fulfilled == true, conditionResults)
            if (results.fulfilled == true) {
                val executed = executeEventActions(triggerEvent, results, conditionResults, detectedAtNs)
                if (executed) {
                    processingState.invalidateConditionResults(eventPlan?.conditionIds ?: triggerEvent.conditions.map { it.id })
                }
            }
        }
    }

    private suspend fun processScreenEvents(
        screenFrame: Bitmap,
        frameGeneration: Long?,
        tileGrid: FrameTileGrid?,
    ) {
        conditionsVerifier.setFrameGeneration(frameGeneration, tileGrid)
        pendingScreenFrame = screenFrame
        pendingTileGrid = tileGrid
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
                val eventPlan = compiledPlan?.eventPlan(screenEvent.id)
                val results = conditionsVerifier.verifyConditions(
                    operator = screenEvent.conditionOperator,
                    conditions = screenEvent.conditions,
                    eventPlan = eventPlan,
                )
                val detectedAtNs = if (results.fulfilled == true) getReportSessionTimestampNs() else null
                val conditionResults = progressListener?.let { results.getAllScreenConditionsResults() }.orEmpty()
                progressListener?.onEventProcessingCompleted(screenEvent, results.fulfilled == true, conditionResults)
                if (results.fulfilled == true) {
                    val executed = executeEventActions(screenEvent, results, conditionResults, detectedAtNs)
                    if (!executed) break
                    processingState.startCooldownIfNeeded(screenEvent)
                    val conditionIds = eventPlan?.conditionIds ?: screenEvent.conditions.map { it.id }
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
            pendingTileGrid = null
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
