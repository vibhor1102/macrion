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
import io.github.vibhor1102.macrion.core.smart.debugging.DebugReportMessage as ProtoDebugReportMessage
import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugConfigurationLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugReportLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toCountersInitProtobuf
import io.github.vibhor1102.macrion.core.smart.debugging.data.mapping.toProtobuf
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugOcrCandidate
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.ConditionProfile
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.ConditionProfileRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.CounterValuesRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.DebugReportOverviewRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.EventOccurrencesRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.EventStateRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.ProcessingTimingRecorder
import io.github.vibhor1102.macrion.core.smart.debugging.engine.recorder.ScreenConditionOccurrenceRecorder
import io.github.vibhor1102.macrion.core.processing.domain.EventOccurrenceTiming
import io.github.vibhor1102.macrion.core.processing.domain.DebugReportTimingListener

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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds


/**
 * Engine for the debugging of a scenario processing.
 *
 * Hot-path callbacks (frame/event/condition timings, counter and event-state staging) execute
 * synchronously on the caller thread with zero closure allocations and zero coroutine hops.
 * Only report persistence operations (session start/end, discard, and fulfilled event occurrences)
 * are serialized onto the single IO writer channel using typed immutable commands.
 */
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

    private sealed interface WriterCommand {
        data class StartSession(
            val epoch: Long,
            val recordReport: Boolean,
            val countersInitMessage: ProtoDebugReportMessage?,
        ) : WriterCommand

        data class WriteOccurrence(
            val epoch: Long,
            val occurrence: DebugReportEventOccurrence,
        ) : WriterCommand

        data class EndSession(
            val epoch: Long,
            val writeReport: Boolean,
            val overview: DebugReportOverview?,
            val conditionProfiles: List<ConditionProfile>?,
        ) : WriterCommand

        data object DiscardReport : WriterCommand
    }

    // Strict FIFO queue exclusively for report file I/O. The writer never mutates in-memory recorders.
    private val writerCommands = Channel<WriterCommand>(Channel.UNLIMITED)
    private val backpressureLock = Any()
    private var pendingWriterCommands: Int = 0
    private var pendingBackpressureOps: Int = 0
    private val backpressureSignal = MutableStateFlow(0)

    // Guards all in-memory recorder state so session transitions remain atomic without IO thread hops.
    private val traceLock = Any()
    private var sessionEpoch: Long = 0L
    private var reportSessionDurationNs: Long = 0L

    // Accessed exclusively by the single IO writer coroutine.
    private var openReportEpoch: Long? = null

    @Volatile private var isReportEnabled: Boolean = false
    @Volatile private var isLiveEventsEnabled: Boolean = false

    private val _isDebuggingSession: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val isDebuggingSession: StateFlow<Boolean> = _isDebuggingSession

    private val _lastEventProcessed: MutableStateFlow<DebugLiveEventOccurrence?> = MutableStateFlow(null)
    val lastEventProcessed: StateFlow<DebugLiveEventOccurrence?> = _lastEventProcessed

    init {
        CoroutineScope(ioDispatcher).launch {
            try {
                for (command in writerCommands) {
                    try {
                        executeWriterCommand(command)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.e(TAG, "Cannot record Smart debugging data", error)
                    } finally {
                        onWriterCommandCompleted()
                    }
                }
            } finally {
                writerCommands.cancel()
                synchronized(backpressureLock) {
                    pendingWriterCommands = 0
                    pendingBackpressureOps = 0
                }
                backpressureSignal.update { it + 1 }
            }
        }
    }

    private suspend fun executeWriterCommand(command: WriterCommand) {
        when (command) {
            is WriterCommand.StartSession -> {
                if (command.recordReport &&
                    debugConfigurationDataSource.isDebugReportEnabled() &&
                    debugReportLocalDataSource.startReportWrite() &&
                    command.countersInitMessage != null &&
                    debugReportLocalDataSource.writeMessageToReport(command.countersInitMessage)
                ) {
                    openReportEpoch = command.epoch
                } else {
                    openReportEpoch = null
                }
            }

            is WriterCommand.WriteOccurrence -> {
                if (openReportEpoch != command.epoch) return
                val written = debugReportLocalDataSource.writeEventOccurrenceToReport(command.occurrence)
                if (!written) openReportEpoch = null
            }

            is WriterCommand.EndSession -> {
                if (command.writeReport &&
                    openReportEpoch == command.epoch &&
                    command.overview != null &&
                    command.conditionProfiles != null &&
                    debugReportLocalDataSource.writeMessageToReport(command.conditionProfiles.toProtobuf())
                ) {
                    debugReportLocalDataSource.stopReportWrite(overview = command.overview)
                }
                if (openReportEpoch == command.epoch) openReportEpoch = null
            }

            WriterCommand.DiscardReport -> {
                openReportEpoch = null
                debugReportLocalDataSource.deleteReport()
            }
        }
    }

    private fun enqueueWriterCommand(command: WriterCommand) {
        synchronized(backpressureLock) {
            pendingWriterCommands += 1
            pendingBackpressureOps += 1
        }
        if (writerCommands.trySend(command).isFailure) {
            onWriterCommandCompleted()
        }
    }

    private fun onWriterCommandCompleted() {
        val shouldSignal = synchronized(backpressureLock) {
            pendingWriterCommands = (pendingWriterCommands - 1).coerceAtLeast(0)
            pendingBackpressureOps = if (pendingWriterCommands == 0) {
                0
            } else {
                (pendingBackpressureOps - 1).coerceAtLeast(0)
            }
            pendingWriterCommands == 0 || pendingBackpressureOps < MAX_PENDING_DEBUG_OPERATIONS
        }
        if (shouldSignal) {
            backpressureSignal.update { it + 1 }
        }
    }

    private fun trackInFlightFrameOp() {
        synchronized(backpressureLock) {
            if (pendingWriterCommands > 0) {
                pendingBackpressureOps += 1
            }
        }
    }

    private fun isBackpressured(): Boolean = synchronized(backpressureLock) {
        pendingWriterCommands > 0 && pendingBackpressureOps >= MAX_PENDING_DEBUG_OPERATIONS
    }

    override suspend fun awaitNextFrameCapacity() {
        while (isBackpressured()) {
            val observed = backpressureSignal.value
            if (!isBackpressured()) return
            backpressureSignal.first { it != observed }
        }
    }

    fun discardReport() {
        enqueueWriterCommand(WriterCommand.DiscardReport)
    }

    override fun onSessionStarted(
        scenario: Scenario,
        counters: List<Counter>,
        generateLiveEvents: Boolean,
        generateReport: Boolean,
        events: List<Event>,
    ) {
        val recordReport = generateReport && debugConfigurationDataSource.isDebugReportEnabled()
        val startedAtMs = SystemClock.elapsedRealtime()
        val epoch: Long
        val countersInitMessage: ProtoDebugReportMessage?

        synchronized(traceLock) {
            sessionEpoch += 1L
            epoch = sessionEpoch
            isReportEnabled = recordReport
            isLiveEventsEnabled = generateLiveEvents
            reportSessionDurationNs = 0L

            overviewRecorder.reset()
            counterValuesRecorder.reset()
            eventStateRecorder.reset()
            eventOccurrencesRecorder.reset()
            screenConditionOccurrenceRecorder.reset()
            processingTimingRecorder.reset()

            if (recordReport) {
                conditionProfileRecorder.start(
                    events.flatMap { it.conditions }.map { it.getValidId() }.toLongArray()
                )
                overviewRecorder.onSessionStart(scenario, startedAtMs, events)
                counterValuesRecorder.onSessionStarted(counters)
                countersInitMessage = counters.toCountersInitProtobuf()
            } else {
                conditionProfileRecorder.reset()
                countersInitMessage = null
            }
            _isDebuggingSession.value = true
        }

        enqueueWriterCommand(
            WriterCommand.StartSession(
                epoch = epoch,
                recordReport = recordReport,
                countersInitMessage = countersInitMessage,
            )
        )
    }

    override fun onConditionChecked(conditionId: Long, durationNs: Long, fulfilled: Boolean) {
        if (!isReportEnabled) return
        synchronized(traceLock) {
            if (isReportEnabled) conditionProfileRecorder.record(conditionId, durationNs, fulfilled)
        }
    }

    override fun onDetectionLoopProcessed(durationNs: Long) {
        if (!isReportEnabled) return
        synchronized(traceLock) {
            if (isReportEnabled) processingTimingRecorder.recordDetectionLoop(durationNs)
        }
    }

    override fun onExecutionLimiterWaited(durationNs: Long) {
        if (!isReportEnabled) return
        synchronized(traceLock) {
            if (isReportEnabled) processingTimingRecorder.recordExecutionLimiterWait(durationNs)
        }
    }

    override fun onReportSessionEnded(sessionDurationNs: Long) {
        if (!isReportEnabled) return
        synchronized(traceLock) {
            if (isReportEnabled) reportSessionDurationNs = sessionDurationNs.coerceAtLeast(0L)
        }
    }

    // Processing started on current frame
    override fun onFrameProcessingStarted() {
        if (!isReportEnabled) return
        val startedAtMs = SystemClock.elapsedRealtime()
        synchronized(traceLock) {
            if (!isReportEnabled) return
            overviewRecorder.onFrameProcessingStarted(startedAtMs)
            trackInFlightFrameOp()
        }
    }

    // Processing started for current Event
    override fun onEventProcessingStarted(event: Event) {
        if (!isReportEnabled && !isLiveEventsEnabled) return
        val startedAtMs = SystemClock.elapsedRealtime()
        synchronized(traceLock) {
            if (!isReportEnabled && !isLiveEventsEnabled) return
            eventOccurrencesRecorder.onEventProcessingStarted(startedAtMs)
            if (!isReportEnabled) return
            screenConditionOccurrenceRecorder.onEventProcessingStarted()
            counterValuesRecorder.onEventProcessingStarted()
            eventStateRecorder.onEventProcessingStarted()
        }
    }

    override fun onEventProcessingCompleted(event: Event, fulfilled: Boolean, results: List<ProcessedConditionResult>) {
        if (!isReportEnabled && !isLiveEventsEnabled) return
        if (!fulfilled && !isLiveEventsEnabled) return

        val completedAtMs = if (isLiveEventsEnabled) SystemClock.elapsedRealtime() else 0L
        val timestamp = if (isLiveEventsEnabled) System.currentTimeMillis() else 0L

        synchronized(traceLock) {
            if (!isReportEnabled && !isLiveEventsEnabled) return
            if (fulfilled) eventOccurrencesRecorder.onEventFulfilled(event.id)
            if (!isLiveEventsEnabled) return

            val processingDurationMs = eventOccurrencesRecorder.getEventDurationMs(completedAtMs)
            @Suppress("UNCHECKED_CAST")
            val liveOccurrence = when (event) {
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
            _lastEventProcessed.value = liveOccurrence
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
        val epoch: Long
        val occurrence: DebugReportEventOccurrence

        synchronized(traceLock) {
            if (!isReportEnabled) return
            epoch = sessionEpoch
            overviewRecorder.onEventFulfilled(event)
            val relativeTimestampMs = timing?.detectedAtNs?.div(NANOSECONDS_PER_MILLISECOND)
                ?: overviewRecorder.sessionDurationMs(completedAtMs)

            @Suppress("UNCHECKED_CAST")
            occurrence = when (event) {
                is ScreenEvent -> {
                    val snapshot = DebugReportEventOccurrence.ScreenEvent(
                        eventId = event.id.databaseId,
                        frameNumber = overviewRecorder.frameCount,
                        relativeTimestampMs = relativeTimestampMs,
                        detectedAtNs = timing?.detectedAtNs,
                        actionsCompletedAtNs = timing?.actionsCompletedAtNs,
                        completedActionCountBeforeInterruption = completedActionCountBeforeInterruption,
                        failedActionIndices = failedActionIndices,
                        conditionsResults = screenConditionOccurrenceRecorder.snapshotResults(),
                        counterChanges = counterValuesRecorder.eventCounterChanges.toList(),
                        eventStateChanges = eventStateRecorder.changes.toList(),
                    )
                    screenConditionOccurrenceRecorder.reset()
                    snapshot
                }

                is TriggerEvent -> DebugReportEventOccurrence.TriggerEvent(
                    eventId = event.id.databaseId,
                    relativeTimestampMs = relativeTimestampMs,
                    detectedAtNs = timing?.detectedAtNs,
                    actionsCompletedAtNs = timing?.actionsCompletedAtNs,
                    completedActionCountBeforeInterruption = completedActionCountBeforeInterruption,
                    failedActionIndices = failedActionIndices,
                    counterChanges = counterValuesRecorder.eventCounterChanges.toList(),
                    eventStateChanges = eventStateRecorder.changes.toList(),
                    conditionsResults = (results as List<ProcessedConditionResult.Trigger>).map { result ->
                        DebugReportConditionResult.TriggerCondition(
                            conditionId = result.condition.id.databaseId,
                            isFulFilled = result.isFulfilled,
                        )
                    },
                )
            }
        }

        enqueueWriterCommand(WriterCommand.WriteOccurrence(epoch = epoch, occurrence = occurrence))
    }

    // Processing ended on current frame
    override fun onFrameProcessingCompleted() {
        if (!isReportEnabled) return
        val completedAtMs = SystemClock.elapsedRealtime()
        synchronized(traceLock) {
            if (!isReportEnabled) return
            overviewRecorder.onFrameProcessingStopped(completedAtMs)
            trackInFlightFrameOp()
        }
    }

    override fun onEventsProcessingCancelled() {
        if (!isReportEnabled && !isLiveEventsEnabled && _lastEventProcessed.value == null) return
        synchronized(traceLock) {
            eventOccurrencesRecorder.discardCurrentTiming()
            if (isReportEnabled) screenConditionOccurrenceRecorder.reset()
            _lastEventProcessed.value = null
        }
    }

    // Image Condition is processed
    override fun onScreenConditionProcessingStarted() {
        if (!isReportEnabled) return
        val startedAtMs = SystemClock.elapsedRealtime()
        synchronized(traceLock) {
            if (isReportEnabled) screenConditionOccurrenceRecorder.onImageConditionProcessingStarted(startedAtMs)
        }
    }

    // Called anyway, even if not matched
    override fun onScreenConditionProcessingCompleted(result: ProcessedConditionResult.Screen) {
        if (!isReportEnabled) return
        val completedAtMs = SystemClock.elapsedRealtime()
        synchronized(traceLock) {
            if (isReportEnabled) {
                screenConditionOccurrenceRecorder.onImageConditionProcessingCompleted(result, completedAtMs)
            }
        }
    }

    override fun onCounterValueChanged(counterName: String, previousValue: Double, newValue: Double) {
        if (!isReportEnabled) return
        synchronized(traceLock) {
            if (isReportEnabled) counterValuesRecorder.onCounterValueChanged(counterName, previousValue, newValue)
        }
    }

    override fun onEventStateChanged(event: Event, newValue: Boolean) {
        if (!isReportEnabled) return
        synchronized(traceLock) {
            if (isReportEnabled) eventStateRecorder.onEventStateChanged(event, newValue)
        }
    }

    override fun onSessionEnded() {
        val epoch: Long
        val writeReport: Boolean
        val conditionProfile: List<ConditionProfile>?
        val overview: DebugReportOverview?

        synchronized(traceLock) {
            epoch = sessionEpoch
            writeReport = isReportEnabled
            isReportEnabled = false
            isLiveEventsEnabled = false

            if (writeReport) {
                conditionProfile = conditionProfileRecorder.snapshot()
                overview = DebugReportOverview(
                    scenarioId = overviewRecorder.scenarioId,
                    duration = reportSessionDurationNs.nanoseconds,
                    frameCount = overviewRecorder.frameCount,
                    averageFrameProcessingDuration = overviewRecorder.averageFrameProcessingDurationMs.milliseconds,
                    imageEventFulfilledCount = overviewRecorder.imageEventFulfilledCount,
                    triggerEventFulfilledCount = overviewRecorder.triggerEventFulfilledCount,
                    counterNames = counterValuesRecorder.counterNames.toSet(),
                    activeDetectionDuration = processingTimingRecorder.activeDetectionDurationNs.nanoseconds,
                    executionLimiterWaitDuration = processingTimingRecorder.executionLimiterWaitDurationNs.nanoseconds,
                    initialEvents = overviewRecorder.initialEvents,
                )
            } else {
                conditionProfile = null
                overview = null
            }

            conditionProfileRecorder.reset()
            processingTimingRecorder.reset()
            overviewRecorder.reset()
            counterValuesRecorder.reset()
            eventStateRecorder.reset()
            eventOccurrencesRecorder.reset()
            screenConditionOccurrenceRecorder.reset()
            _lastEventProcessed.value = null
            _isDebuggingSession.value = false
        }

        enqueueWriterCommand(
            WriterCommand.EndSession(
                epoch = epoch,
                writeReport = writeReport,
                overview = overview,
                conditionProfiles = conditionProfile,
            )
        )
    }

    private fun getLiveScreenEventOccurrence(
        event: ScreenEvent,
        fulfilled: Boolean,
        processingDurationMs: Long,
        timestamp: Long,
        results: List<ProcessedConditionResult.Screen>,
    ): DebugLiveEventOccurrence.Screen =
        DebugLiveEventOccurrence.Screen(
            event = event,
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

    private fun getLiveTriggerEventOccurrence(
        event: TriggerEvent,
        fulfilled: Boolean,
        processingDurationMs: Long,
        timestamp: Long,
        results: List<ProcessedConditionResult.Trigger>,
    ): DebugLiveEventOccurrence.Trigger =
        DebugLiveEventOccurrence.Trigger(
            event = event,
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
            Size(size.x / 2, size.y / 2)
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
