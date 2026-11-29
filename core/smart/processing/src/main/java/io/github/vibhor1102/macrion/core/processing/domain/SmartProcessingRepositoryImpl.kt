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
import io.github.vibhor1102.macrion.core.base.dumpWithTimeout
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioContent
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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
    @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    private val scenarioRepository: IRepository,
    private val detectorEngine: DetectorEngine,
    private val conditionImageWrites: ConditionImageWrites,
): SmartProcessingRepository {

    private val coroutineScopeIo: CoroutineScope =
        CoroutineScope(SupervisorJob() + ioDispatcher)

    private val wakeLock: PowerManager.WakeLock =
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager).let { powerManager ->
            @Suppress("DEPRECATION") // Deprecated except for use case without a layout
            powerManager.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "Macrion::Detection").apply {
                setReferenceCounted(false)
            }
        }


    /** Stop the detection automatically after selected delay */
    private var autoStopJob: Job? = null
    private val detectionSessionLock = Any()
    private var detectionSessionId = 0L
    private var scenarioRevision = 0L

    private data class DetectionRequest(
        val scenarioId: Long,
        val scenarioRevision: Long,
        val detectionSessionId: Long,
    )

    private val _scenarioId: MutableStateFlow<Identifier?> = MutableStateFlow(null)
    override val scenarioId: StateFlow<Identifier?> = _scenarioId

    override val detectionState: Flow<DetectionState> = detectorEngine.state
        .mapNotNull { it.toDetectionState() }

    override val detectionPhase: Flow<DetectionPhase> = detectorEngine.state
        .map { it.toDetectionPhase() }

    override val detectionStopSequence: StateFlow<Long> = detectorEngine.detectionStopSequence

    override val needsEntireScreenCapture: StateFlow<Boolean> = detectorEngine.needsEntireScreenCapture

    override val screenshotRateLimitError: Flow<Int> = detectorEngine.screenshotRateLimitError

    private val shouldKeepScreenOn: Flow<Boolean> = _scenarioId
        .combine(detectionState) { id, state ->
            if (id == null || state != DetectionState.DETECTING) return@combine false

            try {
                scenarioRepository.getScenario(id.databaseId)?.keepScreenOn == true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Could not read the screen-on setting for scenario ${id.databaseId}", error)
                false
            }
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
        synchronized(detectionSessionLock) {
            scenarioRevision++
            _scenarioId.value = identifier
        }

        if (markAsUsed) {
            coroutineScopeIo.launch {
                try {
                    scenarioRepository.markAsUsed(identifier)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.e(TAG, "Could not record usage for scenario ${identifier.databaseId}", error)
                }
            }
        }
    }

    override suspend fun setScenarioIdAndMarkAsUsed(
        expectedScenario: Identifier,
        identifier: Identifier,
    ): Boolean = withContext(NonCancellable) {
        val revision = synchronized(detectionSessionLock) {
            if (_scenarioId.value != expectedScenario) return@withContext false
            val switched = detectorEngine.withPausedRecording {
                scenarioRevision++
                _scenarioId.value = identifier
            }
            if (!switched) return@withContext false
            scenarioRevision
        }

        try {
            scenarioRepository.markAsUsed(identifier)
        } catch (error: Exception) {
            synchronized(detectionSessionLock) {
                if (scenarioRevision == revision) {
                    scenarioRevision++
                    _scenarioId.value = expectedScenario
                }
            }
            throw error
        }
        true
    }

    override fun getScenarioId(): Identifier? = _scenarioId.value

    override fun isRunning(): Boolean =
        detectorEngine.state.value == DetectorState.DETECTING

    override fun isDetectionActive(): Boolean = when (detectorEngine.state.value) {
        DetectorState.STARTING_DETECTION, DetectorState.DETECTING -> true
        else -> false
    }

    override fun isScreenRecordActive(): Boolean =
        detectorEngine.state.value == DetectorState.RECORDING ||
            detectorEngine.state.value == DetectorState.DETECTING

    override fun canRequestDetection(): Boolean = when (detectorEngine.state.value) {
        DetectorState.RECORDING, DetectorState.STARTING_DETECTION, DetectorState.DETECTING,
        DetectorState.STOPPING_DETECTION -> true
        else -> false
    }

    override fun isFullyStopped(): Boolean = detectorEngine.state.value == DetectorState.CREATED

    override fun startScreenRecord(resultCode: Int, data: Intent) {
        detectorEngine.startScreenRecord(resultCode, data)
    }

    override suspend fun startDetection(context: Context, liveDebugging: Boolean, generateReport: Boolean, autoStopDuration: Duration?): Boolean {
        val request = captureDetectionRequest() ?: return false
        val retained = retainDetectionContent { scenarioRepository.getScenarioContent(request.scenarioId) }
        return startRetainedDetection(context, request, retained, liveDebugging, generateReport, autoStopDuration)
    }

    private suspend fun retainDetectionContent(read: suspend () -> ScenarioContent?) =
        conditionImageWrites.retainForRead(paths = { content ->
            content?.screenEvents.orEmpty().flatMap { event ->
                event.conditions.filterIsInstance<ScreenCondition.Image>().map { it.path }
            }
        }, read = read)

    private suspend fun startRetainedDetection(
        context: Context,
        request: DetectionRequest,
        retained: ConditionImageWrites.Retained<ScenarioContent?>,
        liveDebugging: Boolean,
        generateReport: Boolean,
        autoStopDuration: Duration?,
    ): Boolean {
        var accepted = false
        try {
            val content = retained.value ?: return false
            currentCoroutineContext().ensureActive()
            return synchronized(detectionSessionLock) {
                if (!isCurrentRequestLocked(request)) return@synchronized false
                accepted = detectorEngine.startDetection(
                    context = context,
                    scenario = content.scenario,
                    screenEvents = content.screenEvents,
                    triggerEvents = content.triggerEvents,
                    counters = content.counters,
                    liveDebugging = liveDebugging,
                    generateReport = generateReport,
                    onProcessingReleased = { releaseDetectionImages(retained) },
                )
                if (accepted) registerDetectionStartLocked(autoStopDuration)
                accepted
            }
        } finally {
            if (!accepted) releaseDetectionImages(retained)
        }
    }

    private fun releaseDetectionImages(retained: ConditionImageWrites.Retained<ScenarioContent?>) {
        val candidates = retained.release()
        if (candidates.isNotEmpty()) coroutineScopeIo.launch {
            scenarioRepository.discardUnreferencedConditionImages(candidates)
        }
    }

    private fun captureDetectionRequest(): DetectionRequest? = synchronized(detectionSessionLock) {
        val id = _scenarioId.value?.databaseId ?: return@synchronized null
        DetectionRequest(id, scenarioRevision, detectionSessionId)
    }

    private fun isCurrentRequestLocked(request: DetectionRequest): Boolean =
        scenarioRevision == request.scenarioRevision && detectionSessionId == request.detectionSessionId

    private fun registerDetectionStartLocked(autoStopDuration: Duration?) {
        detectionSessionId++
        autoStopJob?.cancel()
        autoStopJob = null
        scheduleAutoStopLocked(autoStopDuration, detectionSessionId)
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
                if (session == detectionSessionId && isDetectionActive()) {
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

    override fun stopScreenRecord() {
        synchronized(detectionSessionLock) {
            detectionSessionId++
            autoStopJob?.cancel()
            autoStopJob = null
            detectorEngine.stopScreenRecord()
            scenarioRevision++
            _scenarioId.value = null
        }
    }

    override suspend fun tryEvent(context: Context, scenario: Scenario, event: ScreenEvent) {
        tryElement(context, scenario) { counters -> ImageEventTry(scenario, counters, event) }
    }

    override suspend fun tryScreenCondition(context: Context, scenario: Scenario, condition: ScreenCondition) {
        tryElement(context, scenario) { counters -> ScreenConditionTry(scenario, counters, condition) }
    }

    override suspend fun tryAction(context: Context,  scenario: Scenario, action: Action) {
        tryElement(context, scenario) { counters -> ActionTry(scenario, counters, action) }
    }

    private suspend fun tryElement(context: Context, scenario: Scenario, createTry: (List<Counter>) -> ScenarioTry) {
        val request = captureDetectionRequest() ?: return
        if (request.scenarioId != scenario.id.databaseId) return
        val retained = retainDetectionContent {
            val elementTry = createTry(scenarioRepository.getCounters(request.scenarioId))
            ScenarioContent(elementTry.scenario, elementTry.screenEvents, elementTry.triggerEvents, elementTry.counters)
        }
        startRetainedDetection(context, request, retained, liveDebugging = true, generateReport = false, autoStopDuration = null)
    }

    @SuppressLint("WakelockTimeout")
    private fun updateWakeLockState(keepScreenOn: Boolean) {
        Log.i(TAG, "updateWakeLockState: keepScreenOn=$keepScreenOn")
        if (keepScreenOn) wakeLock.acquire()
        else if (wakeLock.isHeld) wakeLock.release()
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
