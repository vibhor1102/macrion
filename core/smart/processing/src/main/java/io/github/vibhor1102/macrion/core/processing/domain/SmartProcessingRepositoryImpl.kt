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
@file:JvmName("SmartProcessingRepositoryKt")

package io.github.vibhor1102.macrion.core.processing.domain

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log

import io.github.vibhor1102.macrion.core.base.addDumpTabulationLvl
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.Main
import io.github.vibhor1102.macrion.core.base.dumpWithTimeout
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.data.DetectorEngine
import io.github.vibhor1102.macrion.core.processing.data.DetectorState
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionPhase
import io.github.vibhor1102.macrion.core.processing.domain.model.toDetectionState
import io.github.vibhor1102.macrion.core.processing.domain.model.toDetectionPhase
import io.github.vibhor1102.macrion.core.processing.domain.trying.ActionTry
import io.github.vibhor1102.macrion.core.processing.domain.trying.ScreenConditionTry
import io.github.vibhor1102.macrion.core.processing.domain.trying.ImageEventTry
import io.github.vibhor1102.macrion.core.processing.domain.trying.ScenarioTry

import dagger.hilt.android.qualifiers.ApplicationContext

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import java.io.PrintWriter
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration

@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
internal class SmartProcessingRepositoryImpl @Inject constructor(
    @ApplicationContext context: Context,
    @Dispatcher(Main) mainDispatcher: CoroutineDispatcher,
    @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    private val scenarioRepository: IRepository,
    private val detectorEngine: DetectorEngine,
): SmartProcessingRepository {

    private val coroutineScopeMain: CoroutineScope =
        CoroutineScope(SupervisorJob() + mainDispatcher)
    private val coroutineScopeIo: CoroutineScope =
        CoroutineScope(SupervisorJob() + ioDispatcher)

    private val wakeLock: PowerManager.WakeLock =
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager).let { powerManager ->
            @Suppress("DEPRECATION") // Deprecated except for use case without a layout
            powerManager.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "Macrion::Detection").apply {
                setReferenceCounted(false)
            }
        }

    private var projectionErrorHandler: (() -> Unit)? = null

    /** Stop the detection automatically after selected delay */
    private var autoStopJob: Job? = null
    private val detectionSessionLock = Any()
    private var detectionSessionId = 0L

    private val _scenarioId: MutableStateFlow<Identifier?> = MutableStateFlow(null)
    override val scenarioId: StateFlow<Identifier?> = _scenarioId

    override val detectionState: Flow<DetectionState> = detectorEngine.state
        .mapNotNull { it.toDetectionState() }

    override val detectionPhase: Flow<DetectionPhase> = detectorEngine.state
        .map { it.toDetectionPhase() }

    override val detectionStopSequence: StateFlow<Long> = detectorEngine.detectionStopSequence

    override val screenshotRateLimitError: Flow<Int> = detectorEngine.screenshotRateLimitError

    private val shouldKeepScreenOn: Flow<Boolean> = _scenarioId
        .combine(detectionState) { id, state ->
            id ?: return@combine false
            val scenario = scenarioRepository.getScenario(id.databaseId) ?: return@combine false

            state == DetectionState.DETECTING && scenario.keepScreenOn
        }
        .distinctUntilChanged()

    override val canStartDetection: Flow<Boolean> = scenarioId
        .filterNotNull()
        .flatMapLatest { scenarioRepository.getEventsFlow(it.databaseId) }
        .combine(detectionState) { events, state ->
            if (state == DetectionState.INACTIVE || state == DetectionState.ERROR_NO_NATIVE_LIB)
                return@combine false

            events.forEach {
                event -> if (event.enabledOnStart) return@combine true
            }
            false
        }


    init {
        shouldKeepScreenOn.onEach(::updateWakeLockState).launchIn(coroutineScopeIo)
    }

    override fun setScenarioId(identifier: Identifier, markAsUsed: Boolean) {
        _scenarioId.value = identifier

        if (markAsUsed) {
            coroutineScopeIo.launch { scenarioRepository.markAsUsed(identifier) }
        }
    }

    override suspend fun setScenarioIdAndMarkAsUsed(identifier: Identifier): Unit = withContext(NonCancellable) {
        // Persist before exposing the new scenario as loaded. This makes a successful switch mean that its usage
        // count and last-used timestamp have already been accepted by the database. Once that transaction begins,
        // complete the in-memory part too: cancelling between the two would otherwise record a use for a scenario
        // that was never made current.
        scenarioRepository.markAsUsed(identifier)
        _scenarioId.value = identifier
    }

    override fun setProjectionErrorHandler(handler: () -> Unit) {
        projectionErrorHandler = handler
    }

    override fun getScenarioId(): Identifier? = _scenarioId.value

    override fun isRunning(): Boolean =
        detectorEngine.state.value == DetectorState.DETECTING

    override fun isDetectionActive(): Boolean =
        detectorEngine.state.value == DetectorState.STARTING_DETECTION ||
            detectorEngine.state.value == DetectorState.DETECTING

    override fun isScreenRecordActive(): Boolean =
        detectorEngine.state.value == DetectorState.RECORDING ||
            detectorEngine.state.value == DetectorState.DETECTING

    override fun isFullyStopped(): Boolean = detectorEngine.state.value == DetectorState.CREATED

    override fun startScreenRecord(resultCode: Int, data: Intent) {
        detectorEngine.startScreenRecord(resultCode, data, onRecordingStopped = {
            coroutineScopeMain.launch { projectionErrorHandler?.invoke() }
        })
    }

    override suspend fun startDetection(context: Context, liveDebugging: Boolean, generateReport: Boolean, autoStopDuration: Duration?): Boolean {
        val id = scenarioId.value?.databaseId ?: return false
        val scenario = scenarioRepository.getScenario(id) ?: return false
        val events = scenarioRepository.getScreenEvents(id)
        val triggerEvents = scenarioRepository.getTriggerEvents(id)
        val counters = scenarioRepository.getCounters(id)

        return synchronized(detectionSessionLock) {
            if (scenarioId.value?.databaseId != id) false else detectorEngine.startDetection(
                context = context,
                scenario = scenario,
                screenEvents = events,
                triggerEvents = triggerEvents,
                counters = counters,
                liveDebugging = liveDebugging,
                generateReport = generateReport,
            ).also { started ->
                if (started) {
                    detectionSessionId++
                    autoStopJob?.cancel()
                    autoStopJob = null
                    scheduleAutoStopLocked(autoStopDuration, detectionSessionId)
                }
            }
        }
    }

    override fun scheduleAutoStop(duration: Duration?) {
        synchronized(detectionSessionLock) {
            if (detectorEngine.state.value == DetectorState.DETECTING) {
                scheduleAutoStopLocked(duration, detectionSessionId)
            }
        }
    }

    private fun scheduleAutoStopLocked(duration: Duration?, session: Long) {
        if (duration == null) return
        autoStopJob?.cancel()
        autoStopJob = coroutineScopeIo.launch {
            delay(duration)
            synchronized(detectionSessionLock) {
                if (session == detectionSessionId && detectorEngine.state.value == DetectorState.DETECTING) {
                    stopDetectionLocked()
                }
            }
        }
    }

    override fun stopDetection() {
        synchronized(detectionSessionLock) { stopDetectionLocked() }
    }

    private fun stopDetectionLocked() {
        detectionSessionId++
        detectorEngine.stopDetection()
        autoStopJob?.cancel()
        autoStopJob = null
    }

    override fun adoptScreenRecord() {
        detectorEngine.startScreenRecord(0, Intent(), {
            coroutineScopeMain.launch { projectionErrorHandler?.invoke() }
        }, useCurrentProjection = true)
    }

    override suspend fun detachScreenRecord(): Boolean {
        projectionErrorHandler = null
        synchronized(detectionSessionLock) {
            detectionSessionId++
            autoStopJob?.cancel(); autoStopJob = null
            detectorEngine.stopScreenRecord(preserveCapture = true)
        }
        _scenarioId.value = null
        return kotlinx.coroutines.withTimeoutOrNull(5_000) {
            detectorEngine.state.first { it == DetectorState.CREATED }; true
        } == true
    }

    override fun stopScreenRecord() {
        projectionErrorHandler = null
        synchronized(detectionSessionLock) {
            detectionSessionId++
            autoStopJob?.cancel()
            autoStopJob = null
            detectorEngine.stopScreenRecord()
        }

        _scenarioId.value = null
    }

    override suspend fun tryEvent(context: Context, scenario: Scenario, event: ScreenEvent) {
        val counters = scenarioRepository.getCounters(scenario.id.databaseId)
        val triedElement = ImageEventTry(scenario, counters, event)

        tryElement(
            context,
            triedElement,
        )
    }

    override suspend fun tryScreenCondition(context: Context, scenario: Scenario, condition: ScreenCondition) {
        val counters = scenarioRepository.getCounters(scenario.id.databaseId)
        val triedElement = ScreenConditionTry(scenario, counters, condition)

        tryElement(
            context = context,
            elementTry = triedElement,
        )
    }

    override suspend fun tryAction(context: Context,  scenario: Scenario, action: Action) {
        val counters = scenarioRepository.getCounters(scenario.id.databaseId)

        tryElement(
            context = context,
            elementTry = ActionTry(scenario, counters, action),
        )
    }

    private fun tryElement(context: Context, elementTry: ScenarioTry) {
        Log.d(TAG, "Trying element: Scenario=${elementTry.scenario}; ImageEvents=${elementTry.screenEvents}")
        detectorEngine.startDetection(
            context = context,
            scenario = elementTry.scenario,
            screenEvents = elementTry.screenEvents,
            triggerEvents = elementTry.triggerEvents,
            counters = elementTry.counters,
            liveDebugging = true,
            generateReport = false,
        )
    }

    @SuppressLint("WakelockTimeout")
    private fun updateWakeLockState(keepScreenOn: Boolean) {
        Log.i(TAG, "updateWakeLockState: keepScreenOn=$keepScreenOn")
        if (keepScreenOn) wakeLock.acquire()
        else wakeLock.release()
    }

    override fun dump(writer: PrintWriter, prefix: CharSequence) {
        val contentPrefix = prefix.addDumpTabulationLvl()

        writer.apply {
            append(prefix).println("* SmartProcessingRepository:")

            append(contentPrefix)
                .append("- scenarioId=${scenarioId.value}; ")
                .append("canStartDetection=${canStartDetection.dumpWithTimeout() ?: false}; ")
                .append("detectionState=${detectionState.dumpWithTimeout() ?: DetectionState.INACTIVE}; ")
                .println()
        }
    }
}

private const val TAG = "SmartProcessingRepository"

/** The minimum detection quality for the algorithm. */
const val DETECTION_QUALITY_MIN = io.github.vibhor1102.macrion.core.detection.DETECTION_QUALITY_MIN
