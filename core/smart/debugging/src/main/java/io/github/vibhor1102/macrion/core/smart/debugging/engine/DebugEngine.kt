/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.smart.debugging.engine

import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.util.Size

import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingListener
import io.github.vibhor1102.macrion.core.processing.domain.model.ProcessedConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugConfigurationLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugReportLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugOcrCandidate
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.CounterValuesRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.DebugReportOverviewRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.EventOccurrencesRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.EventStateRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toCountersInitProtobuf
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.ScreenConditionOccurrenceRecorder
import io.github.vibhor1102.macrion.core.processing.domain.EventOccurrenceTiming
import io.github.vibhor1102.macrion.core.processing.domain.DebugReportTimingListener
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.ConditionProfileRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.ProcessingTimingRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toProtobuf

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

import javax.inject.Inject
import javax.inject.Singleton
import kotlin.collections.toList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds


/** Engine for the debugging of a scenario processing. */
@Singleton
internal class DebugEngine @Inject constructor(
    @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    private val debugReportLocalDataSource: DebugReportLocalDataSource,
    private val debugConfigurationDataSource: DebugConfigurationLocalDataSource,
    private val overviewRecorder: DebugReportOverviewRecorder,
    private val eventOccurrencesRecorder: EventOccurrencesRecorder,
    private val screenConditionOccurrenceRecorder: ScreenConditionOccurrenceRecorder,
    private val counterValuesRecorder: CounterValuesRecorder,
    private val eventStateRecorder: EventStateRecorder,
    private val conditionProfileRecorder: ConditionProfileRecorder,
    private val processingTimingRecorder: ProcessingTimingRecorder,
) : SmartProcessingListener, DebugReportTimingListener {

    // A report operation may suspend on file access. Complete it before running the next callback.
    private val recordingWork = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val pendingOperations = MutableStateFlow(0)

    @Volatile private var isReportEnabled: Boolean = false
    @Volatile private var isLiveEventsEnabled: Boolean = false
    // Accessed only by the recording queue.
    private var hasOpenReport = false
    private var shouldGenerateLiveEvents: Boolean = false
    private var reportSessionDurationNs: Long = 0L

    private val _isDebuggingSession: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val isDebuggingSession: StateFlow<Boolean> = _isDebuggingSession

    private val _lastEventProcessed: MutableStateFlow<DebugLiveEventOccurrence?> = MutableStateFlow(null)
    val lastEventProcessed: StateFlow<DebugLiveEventOccurrence?> = _lastEventProcessed

    init {
        CoroutineScope(ioDispatcher).launch {
            try {
                for (operation in recordingWork) {
                    try {
                        operation()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.e(TAG, "Cannot record Smart debugging data", error)
                    } finally {
                        finishOperation()
                    }
                }
            } finally {
                recordingWork.cancel()
                pendingOperations.value = 0
            }
        }
    }

    private fun record(operation: suspend () -> Unit) {
        pendingOperations.update { it + 1 }
        if (recordingWork.trySend(operation).isFailure) finishOperation()
    }

    private fun recordToOpenReport(operation: suspend () -> Unit) {
        record { if (hasOpenReport) operation() }
    }

    private fun finishOperation() {
        pendingOperations.update { (it - 1).coerceAtLeast(0) }
    }

    override suspend fun awaitNextFrameCapacity() {
        if (pendingOperations.value >= MAX_PENDING_DEBUG_OPERATIONS) {
            pendingOperations.first { it < MAX_PENDING_DEBUG_OPERATIONS }
        }
    }

    fun discardReport() {
        record {
            hasOpenReport = false
            debugReportLocalDataSource.deleteReport()
        }
    }

    override fun onSessionStarted(
        scenario: Scenario,
        counters: List<Counter>,
        generateLiveEvents: Boolean,
        generateReport: Boolean,
        events: List<Event>,
    ) {
        val recordReport = generateReport && debugConfigurationDataSource.isDebugReportEnabled()
        isReportEnabled = recordReport
        isLiveEventsEnabled = generateLiveEvents
        if (recordReport) {
            conditionProfileRecorder.start(events.flatMap { it.conditions }.map { it.getValidId() }.toLongArray())
        } else {
            conditionProfileRecorder.reset()
        }
        processingTimingRecorder.reset()
        reportSessionDurationNs = 0L
        val startedAtMs = SystemClock.elapsedRealtime()

        record {
            shouldGenerateLiveEvents = generateLiveEvents
            _isDebuggingSession.value = true

            if (recordReport && debugConfigurationDataSource.isDebugReportEnabled()) {
                overviewRecorder.onSessionStart(scenario, startedAtMs, events)
                counterValuesRecorder.onSessionStarted(counters)

                hasOpenReport = debugReportLocalDataSource.startReportWrite() &&
                    debugReportLocalDataSource.writeMessageToReport(counters.toCountersInitProtobuf())
            }
        }
    }

    override fun onConditionChecked(conditionId: Long, durationNs: Long, fulfilled: Boolean) {
        if (isReportEnabled) {
            conditionProfileRecorder.record(conditionId, durationNs, fulfilled)
        }
    }

    override fun onDetectionLoopProcessed(durationNs: Long) {
        if (isReportEnabled) processingTimingRecorder.recordDetectionLoop(durationNs)
    }

    override fun onExecutionLimiterWaited(durationNs: Long) {
        if (isReportEnabled) processingTimingRecorder.recordExecutionLimiterWait(durationNs)
    }

    override fun onReportSessionEnded(sessionDurationNs: Long) {
        if (isReportEnabled) reportSessionDurationNs = sessionDurationNs.coerceAtLeast(0L)
    }

    // Processing started on current frame
    override fun onFrameProcessingStarted() {
        if (!isReportEnabled) return
        val startedAtMs = SystemClock.elapsedRealtime()
        recordToOpenReport {
            overviewRecorder.onFrameProcessingStarted(startedAtMs)
        }
    }

    // Processing started for current Event
    override fun onEventProcessingStarted(event: Event) {
        val writeReport = isReportEnabled
        if (!writeReport && !isLiveEventsEnabled) return
        val startedAtMs = SystemClock.elapsedRealtime()
        record {
            eventOccurrencesRecorder.onEventProcessingStarted(startedAtMs)

            if (!writeReport || !hasOpenReport) return@record
            screenConditionOccurrenceRecorder.onEventProcessingStarted()
            counterValuesRecorder.onEventProcessingStarted()
            eventStateRecorder.onEventProcessingStarted()
        }
    }

    override fun onEventProcessingCompleted(event: Event, fulfilled: Boolean, results: List<ProcessedConditionResult>) {
        if (!isReportEnabled && !isLiveEventsEnabled) return
        val completedAtMs = SystemClock.elapsedRealtime()
        val timestamp = System.currentTimeMillis()
        record {
            if (fulfilled) eventOccurrencesRecorder.onEventFulfilled(event.id)
            if (!shouldGenerateLiveEvents) return@record

            val processingDurationMs = eventOccurrencesRecorder.getEventDurationMs(completedAtMs)
            _lastEventProcessed.update {
                @Suppress("UNCHECKED_CAST")
                when (event) {
                    is ScreenEvent -> getLiveScreenEventOccurrence(
                        event = event,
                        fulfilled = fulfilled,
                        processingDurationMs = processingDurationMs,
                        timestamp = timestamp,
                        results = results as List<ProcessedConditionResult.Screen>,
                    )
                    is TriggerEvent -> getLiveTriggerEventOccurrence(
                        event = event,
                        fulfilled = fulfilled,
                        processingDurationMs = processingDurationMs,
                        timestamp = timestamp,
                        results = results as List<ProcessedConditionResult.Trigger>,
                    )
                }
            }
        }
    }

    // Processing ended for current Event
    override fun onEventActionsExecuted(
        event: Event,
        results: List<ProcessedConditionResult>,
        timing: EventOccurrenceTiming?,
        failedActionIndices: List<Int>,
    ) = recordEventOccurrence(event, results, timing, null, failedActionIndices)

    override fun onEventActionsInterrupted(
        event: Event,
        results: List<ProcessedConditionResult>,
        timing: EventOccurrenceTiming?,
        completedActionCount: Int,
        failedActionIndices: List<Int>,
    ) = recordEventOccurrence(event, results, timing, completedActionCount, failedActionIndices)

    private fun recordEventOccurrence(
        event: Event,
        results: List<ProcessedConditionResult>,
        timing: EventOccurrenceTiming?,
        completedActionCountBeforeInterruption: Int?,
        failedActionIndices: List<Int>,
    ) {
        if (!isReportEnabled) return
        val completedAtMs = SystemClock.elapsedRealtime()
        recordToOpenReport {
            overviewRecorder.onEventFulfilled(event)
            val relativeTimestampMs = timing?.detectedAtNs?.div(NANOSECONDS_PER_MILLISECOND)
                ?: overviewRecorder.sessionDurationMs(completedAtMs)

            @Suppress("UNCHECKED_CAST")
            hasOpenReport = when (event) {
                is ScreenEvent -> {
                    val written = writeImageEventToReport(
                        event, timing, relativeTimestampMs, completedActionCountBeforeInterruption, failedActionIndices,
                    )
                    screenConditionOccurrenceRecorder.reset()
                    written
                }

                is TriggerEvent ->
                    writeTriggerEventToReport(
                        event, results as List<ProcessedConditionResult.Trigger>, timing, relativeTimestampMs,
                        completedActionCountBeforeInterruption, failedActionIndices,
                    )
            }
        }
    }

    // Processing ended on current frame
    override fun onFrameProcessingCompleted() {
        if (!isReportEnabled) return
        val completedAtMs = SystemClock.elapsedRealtime()
        recordToOpenReport {
            overviewRecorder.onFrameProcessingStopped(completedAtMs)
        }
    }

    override fun onEventsProcessingCancelled() {
        val writeReport = isReportEnabled
        record {
            _lastEventProcessed.value = null
            eventOccurrencesRecorder.discardCurrentTiming()
            if (writeReport) screenConditionOccurrenceRecorder.reset()
        }
    }

    // Image Condition is processed
    override fun onScreenConditionProcessingStarted() {
        if (!isReportEnabled) return
        val startedAtMs = SystemClock.elapsedRealtime()
        recordToOpenReport {
            screenConditionOccurrenceRecorder.onImageConditionProcessingStarted(startedAtMs)
        }
    }

    // Called anyway,even if not matched
    override fun onScreenConditionProcessingCompleted(result: ProcessedConditionResult.Screen) {
        if (!isReportEnabled) return
        val completedAtMs = SystemClock.elapsedRealtime()
        recordToOpenReport {
            screenConditionOccurrenceRecorder.onImageConditionProcessingCompleted(result, completedAtMs)
        }
    }

    override fun onCounterValueChanged(counterName: String, previousValue: Double, newValue: Double) {
        if (!isReportEnabled) return
        recordToOpenReport {
            counterValuesRecorder.onCounterValueChanged(counterName, previousValue, newValue)
        }
    }

    override fun onEventStateChanged(event: Event, newValue: Boolean) {
        if (!isReportEnabled) return
        recordToOpenReport {
            eventStateRecorder.onEventStateChanged(event, newValue)
        }
    }

    override fun onSessionEnded() {
        val writeReport = isReportEnabled
        isReportEnabled = false
        isLiveEventsEnabled = false
        val conditionProfile = if (writeReport) conditionProfileRecorder.snapshot() else emptyList()
        val activeDetectionDurationNs = processingTimingRecorder.activeDetectionDurationNs
        val executionLimiterWaitDurationNs = processingTimingRecorder.executionLimiterWaitDurationNs
        val sessionDurationNs = reportSessionDurationNs
        conditionProfileRecorder.reset()
        processingTimingRecorder.reset()

        record {
            try {
                if (writeReport && hasOpenReport &&
                    debugReportLocalDataSource.writeMessageToReport(conditionProfile.toProtobuf())
                ) {
                    debugReportLocalDataSource.stopReportWrite(
                        overview = DebugReportOverview(
                            scenarioId = overviewRecorder.scenarioId,
                            duration = sessionDurationNs.nanoseconds,
                            frameCount = overviewRecorder.frameCount,
                            averageFrameProcessingDuration = overviewRecorder.averageFrameProcessingDurationMs.milliseconds,
                            imageEventFulfilledCount = overviewRecorder.imageEventFulfilledCount,
                            triggerEventFulfilledCount = overviewRecorder.triggerEventFulfilledCount,
                            counterNames = counterValuesRecorder.counterNames,
                            activeDetectionDuration = activeDetectionDurationNs.nanoseconds,
                            executionLimiterWaitDuration = executionLimiterWaitDurationNs.nanoseconds,
                            initialEvents = overviewRecorder.initialEvents,
                        )
                    )
                }
            } finally {
                hasOpenReport = false
                overviewRecorder.reset()
                counterValuesRecorder.reset()
                eventStateRecorder.reset()
                eventOccurrencesRecorder.reset()
                screenConditionOccurrenceRecorder.reset()
                _lastEventProcessed.value = null
                _isDebuggingSession.value = false
                shouldGenerateLiveEvents = false
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun getLiveScreenEventOccurrence(
        event: Event,
        fulfilled: Boolean,
        processingDurationMs: Long,
        timestamp: Long,
        results: List<ProcessedConditionResult.Screen>,
    ): DebugLiveEventOccurrence.Screen =
        DebugLiveEventOccurrence.Screen(
            event = event as ScreenEvent,
            fulfilled = fulfilled,
            fulfilledCount = eventOccurrencesRecorder.getEventOccurrences(event.id),
            processingDurationMs = processingDurationMs,
            timestamp = timestamp,
            conditionsResults = results.map { result ->
                DebugLiveEventConditionResult.Screen(
                    condition = result.condition,
                    isFulfilled = result.isFulfilled,
                    isDetected = result.haveBeenDetected,
                    confidenceRate = result.confidenceRate,
                    detectionArea = result.getDetectionArea(),
                    recognizedText = result.recognizedText,
                    detectedNumber = result.detectedNumber,
                    ocrCandidates = result.ocrCandidates.map { candidate ->
                        DebugOcrCandidate(
                            bounds = candidate.bounds,
                            text = candidate.text,
                            recognitionConfidence = candidate.recognitionConfidence,
                            matchScore = candidate.matchScore,
                        )
                    },
                )
            },
        )

    @Suppress("UNCHECKED_CAST")
    private fun getLiveTriggerEventOccurrence(
        event: Event,
        fulfilled: Boolean,
        processingDurationMs: Long,
        timestamp: Long,
        results: List<ProcessedConditionResult.Trigger>,
    ): DebugLiveEventOccurrence.Trigger =
        DebugLiveEventOccurrence.Trigger(
            event = event as TriggerEvent,
            fulfilled = fulfilled,
            fulfilledCount = eventOccurrencesRecorder.getEventOccurrences(event.id),
            processingDurationMs = processingDurationMs,
            timestamp = timestamp,
            conditionsResults = results.map { result ->
                DebugLiveEventConditionResult.Trigger(
                    condition = result.condition,
                    isFulfilled = result.isFulfilled,
                )
            },
        )

    private suspend fun writeImageEventToReport(
        event: ScreenEvent,
        timing: EventOccurrenceTiming?,
        relativeTimestampMs: Long,
        completedActionCountBeforeInterruption: Int?,
        failedActionIndices: List<Int>,
    ): Boolean =
        debugReportLocalDataSource.writeEventOccurrenceToReport(
            occurrence = DebugReportEventOccurrence.ScreenEvent(
                eventId = event.id.databaseId,
                frameNumber = overviewRecorder.frameCount,
                relativeTimestampMs = relativeTimestampMs,
                detectedAtNs = timing?.detectedAtNs,
                actionsCompletedAtNs = timing?.actionsCompletedAtNs,
                completedActionCountBeforeInterruption = completedActionCountBeforeInterruption,
                failedActionIndices = failedActionIndices,
                conditionsResults = screenConditionOccurrenceRecorder.screenConditionResults.toList(),
                counterChanges = counterValuesRecorder.eventCounterChanges.toList(),
                eventStateChanges = eventStateRecorder.changes.toList(),
            )
        )

    private suspend fun writeTriggerEventToReport(
        event: TriggerEvent,
        results: List<ProcessedConditionResult.Trigger>,
        timing: EventOccurrenceTiming?,
        relativeTimestampMs: Long,
        completedActionCountBeforeInterruption: Int?,
        failedActionIndices: List<Int>,
    ): Boolean =
        debugReportLocalDataSource.writeEventOccurrenceToReport(
            occurrence = DebugReportEventOccurrence.TriggerEvent(
                eventId = event.id.databaseId,
                relativeTimestampMs = relativeTimestampMs,
                detectedAtNs = timing?.detectedAtNs,
                actionsCompletedAtNs = timing?.actionsCompletedAtNs,
                completedActionCountBeforeInterruption = completedActionCountBeforeInterruption,
                failedActionIndices = failedActionIndices,
                counterChanges = counterValuesRecorder.eventCounterChanges.toList(),
                eventStateChanges = eventStateRecorder.changes.toList(),
                conditionsResults = results.map { result ->
                    DebugReportConditionResult.TriggerCondition(
                        conditionId = result.condition.id.databaseId,
                        isFulFilled = result.isFulfilled,
                    )
                }
            )
        )

}

private const val NANOSECONDS_PER_MILLISECOND = 1_000_000L
internal const val MAX_PENDING_DEBUG_OPERATIONS = 4_096

private fun ProcessedConditionResult.Screen.getDetectionArea(): Rect? {
    val pos = position ?: return null
    val size = size ?: return null

    val halfSize = when (val cond = condition) {
        is ScreenCondition.Color ->
            Size(cond.detectionArea.width() / 2, cond.detectionArea.height() / 2)

        is ScreenCondition.Image,
        is ScreenCondition.Text,
        is ScreenCondition.Number ->
            Size(size.x / 2,  size.y / 2)
    }

    return if (pos.x == 0 && pos.y == 0) Rect()
    else Rect(
        pos.x - halfSize.width,
        pos.y - halfSize.height,
        pos.x + halfSize.width,
        pos.y + halfSize.height,
    )
}

private const val TAG = "DebugEngine"
