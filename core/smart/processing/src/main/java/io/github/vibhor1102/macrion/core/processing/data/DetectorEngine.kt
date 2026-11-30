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
package io.github.vibhor1102.macrion.core.processing.data

import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.media.Image
import android.media.projection.MediaProjectionManager
import android.os.SystemClock
import android.util.Log

import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.OCRModelsRepository
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.NativeDetector
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.data.processor.ScenarioProcessor
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingListener
import io.github.vibhor1102.macrion.core.processing.domain.DebugReportTimingListener

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.system.measureNanoTime
import kotlin.time.Duration.Companion.milliseconds

/**
 * Detects [ScreenEvent] conditions on a display and execute its actions.
 *
 * In order to detect, you must start recording the screen to get images to detect on, this can be done by calling
 * [startScreenRecord]. Or, you can start the detection of a list of [ScreenEvent] by using [startDetection].
 * The states of the recording and the detection are available in [state].
 * Once you no longer needs to capture or detect, call [stopDetection] or [stopScreenRecord] to release all processing resources.
 */
@Singleton
class DetectorEngine @Inject constructor(
    @param:Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    private val displayConfigManager: DisplayConfigManager,
    private val bitmapRepository: BitmapRepository,
    private val scalingManager: ScalingManager,
    private val displayRecorder: DisplayRecorder,
    private val actionExecutor: AndroidActionExecutor,
    private val settingsRepository: SettingsRepository,
    private val appComponentsProvider: AppComponentsProvider,
    private val debuggingListener: SmartProcessingListener,
    private val debugReportTimingListener: DebugReportTimingListener,
    private val ocrModelsRepository: OCRModelsRepository,
) {

    private val _screenshotRateLimitError = MutableSharedFlow<Int>(extraBufferCapacity = 1)
    val screenshotRateLimitError: SharedFlow<Int> = _screenshotRateLimitError

    /** Process the events conditions to detect them on the screen. */
    private var scenarioProcessor: ScenarioProcessor? = null
    /** Detect the condition images on the screen image. */
    private var imageDetector: ImageDetector? = null
    private var onProcessingReleased: (() -> Unit)? = null

    private val recordingLock = Any()

    /** Coroutine scope for the image processing. */
    private var processingScope: CoroutineScope? = null
    /** Coroutine job for the image currently processed. */
    private var processingJob: Job? = null
    /** Coroutine job starting the media projection. Teardown must wait for it before releasing the projection. */
    private var recordingStartJob: Job? = null
    /** Coroutine job for the cleaning of the detection once stopped. */
    private var processingShutdownJob: Job? = null
    /** Prevent repeated teardown callbacks from scheduling competing projection shutdowns. */
    @Volatile private var recordingStopJob: Job? = null
    // A lazy job owns teardown as soon as it is published, even before it is started.
    private val isRecordingStopPending: Boolean
        get() = recordingStopJob?.isCompleted == false
    /** Coroutine job for the debounced orientation change handler. */
    private var orientationChangeJob: Job? = null

    /**
     * When true, [processScreenImages] will exit its loop after the current frame finishes rather
     * than being canceled mid-execution. Used by orientation-change handling so in-progress action
     * sequences are not interrupted.
     */
    @Volatile private var orientationChangeRequested: Boolean = false

    private val geometryRevision = AtomicLong()
    @Volatile private var appliedGeometryRevision = 0L
    private val _needsEntireScreenCapture = MutableStateFlow(false)
    val needsEntireScreenCapture: StateFlow<Boolean> = _needsEntireScreenCapture
    private val displayGeometryListener: (Context) -> Unit = { onScreenGeometryChanged() }

    /** Backing property for [state].*/
    private val _state = MutableStateFlow(DetectorState.CREATED)
    /** Current state of the detector. */
    internal val state: StateFlow<DetectorState> = _state

    /** Scenario currently processed. Null if not detecting. */
    private var minProcessingDurationNs: Long = DEFAULT_MIN_PROCESSING_DURATION_NS
    /** Report timing receiver for the current detection session, or null when report generation is disabled. */
    private var activeDebugReportTimingListener: DebugReportTimingListener? = null
    private var debugSessionStarted = false
    private val _detectionStopSequence = MutableStateFlow(0L)
    internal val detectionStopSequence: StateFlow<Long> = _detectionStopSequence
    /** Monotonic origin shared by all timestamps in the current generated report. */
    private var debugReportSessionStartNs: Long? = null
    /** True only for the user-configured rate limit; the unlimited-mode safety delay is not reported as limiter time. */
    private var isExecutionLimiterEnabled: Boolean = false

    internal fun withPausedRecording(action: () -> Unit): Boolean = synchronized(recordingLock) {
        if (_state.value != DetectorState.RECORDING || isRecordingStopPending) return@synchronized false
        action()
        true
    }

    /**
     * Start the screen detection.
     *
     * This requires the media projection permission code and its data intent, they both can be retrieved using the
     * results of the activity intent provided by [MediaProjectionManager.createScreenCaptureIntent] (this Intent shows
     * the dialog warning about screen recording privacy). If Android cannot start recording, release the partial
     * capture so the user can request permission again.
     *
     * Once started, you can use [startDetection]. Once you are done, call [stopScreenRecord].
     *
     * @param resultCode the result code provided by the screen capture intent activity result callback
     * [android.app.Activity.onActivityResult]
     * @param data the data intent provided by the screen capture intent activity result callback
     * [android.app.Activity.onActivityResult]
     */
    internal fun startScreenRecord(
        resultCode: Int,
        data: Intent,
    ) {
        synchronized(recordingLock) {
            if (_state.value != DetectorState.CREATED) {
                Log.w(TAG, "startScreenRecord: Screen record is already started")
                return
            }

            val displaySize = displayConfigManager.displayConfig.sizePx
            if (displaySize.x <= 0 || displaySize.y <= 0) {
                Log.w(TAG, "startScreenRecord: Invalid display size $displaySize")
                return
            }

            Log.i(TAG, "startScreenRecord")

            val scope = CoroutineScope(ioDispatcher.limitedParallelism(1))
            processingScope = scope

            displayConfigManager.addDisplayGeometryListener(displayGeometryListener)

            val startJob = scope.launch(start = CoroutineStart.LAZY) {
                val ready = try {
                    displayRecorder.startProjection(
                        resultCode,
                        data,
                        stoppedListener = {
                            Log.w(TAG, "projection lost")
                            this@DetectorEngine.stopScreenRecord()
                        },
                        onContentResize = { onScreenGeometryChanged() },
                        onContentVisibleAgain = ::onScreenGeometryChanged,
                    )
                    if (displayRecorder.startScreenRecord(displaySize)) {
                        displayRecorder.validateScreenCapture()
                    } else null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.e(TAG, "Could not start screen capture", error)
                    null
                }
                if (ready == null) {
                    stopScreenRecord()
                    return@launch
                }

                synchronized(recordingLock) {
                    if (!isRecordingStopPending) {
                        _state.value = if (ready) DetectorState.RECORDING else DetectorState.ERROR_SCREEN_IMAGE_CAPTURE_FAILED
                    }
                }
            }

            recordingStartJob = startJob
            _state.value = DetectorState.TRANSITIONING
            _needsEntireScreenCapture.value = false
            startJob.start()
        }
    }

    /**
     * Start the screen detection.
     *
     * After calling this method, all [Image] displayed on the screen will be checked for the provided clicks conditions
     * fulfillment. For each image, the first event in the list that is detected will be notified through the provided
     * callback.
     * [state] should be RECORDING to capture. Detection can be stopped with [stopDetection] or [stopScreenRecord].
     */
    internal fun startDetection(
        context: Context,
        scenario: Scenario,
        screenEvents: List<ScreenEvent>,
        triggerEvents: List<TriggerEvent>,
        counters: List<Counter>,
        liveDebugging: Boolean,
        generateReport: Boolean,
        onProcessingReleased: (() -> Unit)? = null,
        imageDetectorFactory: () -> ImageDetector? = NativeDetector::newInstance,
    ): Boolean {
        val scope = synchronized(recordingLock) {
            if (_state.value != DetectorState.RECORDING || isRecordingStopPending) return false
            processingScope ?: return false
        }

        if (displayRecorder.isCaptureAreaIncompatible()) return false
        val detector = imageDetectorFactory()

        synchronized(recordingLock) {
            if (processingScope !== scope || _state.value != DetectorState.RECORDING || isRecordingStopPending) {
                detector?.close()
                return false
            }
            if (detector == null) {
                Log.e(TAG, "startDetection: native library not found.")
                _state.value = DetectorState.ERROR_NATIVE_DETECTOR_LIB_NOT_FOUND
                return false
            }

            imageDetector = detector
            this.onProcessingReleased = onProcessingReleased
            val setupJob = scope.newProcessingJob {
                // Setup native detector
                detector.init()
                currentCoroutineContext().ensureActive()

                if (!detector.loadRequiredOcrModels(ocrModelsRepository, screenEvents)) {
                    detector.close()
                    imageDetector = null
                    releaseProcessingOwner()
                    _state.value = DetectorState.ERROR_OCR_MODEL_NOT_FOUND
                    return@newProcessingJob
                }

                // Clear image cache and compute scaling info for detection
                bitmapRepository.clearCache()

                // Set the display projection to the scaled size
                val physicalDisplaySize = displayConfigManager.displayConfig.sizePx
                val scaledScreenSize = scalingManager.startScaling(
                    quality = scenario.detectionQuality.toDouble(),
                    screenEvents = screenEvents,
                )
                displayRecorder.resizeDisplay(scaledScreenSize, physicalDisplaySize)
                bitmapRepository.resizeCacheForDetection(computeDetectionBitmapsBytes(scaledScreenSize, screenEvents))
                currentCoroutineContext().ensureActive()

                // Compute minimal processing duration
                val frameLimit = scenario.computeRate
                isExecutionLimiterEnabled = frameLimit > 0.0
                minProcessingDurationNs =
                    if (frameLimit <= 0.0) DEFAULT_MIN_PROCESSING_DURATION_NS
                    else (ONE_SECOND_IN_NANO / frameLimit).toLong()

                Log.i(TAG, "Process scenario at ${if (frameLimit == 0.0) "unlimited" else frameLimit} FPS " +
                        "(${minProcessingDurationNs}ns per loop)")

                // Capture the report origin synchronously, before any processing callbacks can be queued.
                debugReportSessionStartNs = SystemClock.elapsedRealtimeNanos().takeIf { generateReport }

                // Setup listeners if needed
                if (liveDebugging || generateReport) {
                    debuggingListener.onSessionStarted(
                        scenario = scenario,
                        counters = counters,
                        generateLiveEvents = liveDebugging,
                        generateReport = generateReport,
                        conditions = screenEvents.flatMap { it.conditions } + triggerEvents.flatMap { it.conditions },
                    )
                    debugSessionStarted = true
                }
                activeDebugReportTimingListener = debugReportTimingListener.takeIf { generateReport }

                // Instantiate the processor and initialize its detection state.
                scenarioProcessor = ScenarioProcessor(
                    processingTag = appComponentsProvider.originalAppId,
                    imageDetector = detector,
                    scalingManager = scalingManager,
                    randomize = scenario.randomize,
                    screenEvents = screenEvents,
                    triggerEvents = triggerEvents,
                    counters = counters,
                    bitmapSupplier = bitmapRepository::getImageConditionBitmap,
                    androidExecutor = actionExecutor,
                    unblockWorkaroundEnabled = settingsRepository.isInputBlockWorkaroundEnabled(),
                    onStopRequested = { stopDetection() },
                    onScreenshotRateLimitExceeded = {
                        stopDetection()
                        _screenshotRateLimitError.tryEmit(settingsRepository.getScreenshotRateLimitPerMinute())
                    },
                    progressListener = if (liveDebugging || generateReport) debuggingListener else null,
                    debugReportTimingListener = activeDebugReportTimingListener,
                    reportSessionStartNs = debugReportSessionStartNs,
                    canDispatchGesture = {
                        isReadyToProcessFrame() && displayConfigManager.isDisplayRotationCurrent()
                    },
                )
                currentCoroutineContext().ensureActive()
                scenarioProcessor?.onScenarioStart(context)

                currentCoroutineContext().ensureActive()
                processScreenImages()
            }
            processingJob = setupJob
            _state.value = DetectorState.STARTING_DETECTION
            setupJob.start()
            return true
        }
    }

    /**
     * Update the existing virtual display after a geometry change. Capture areas smaller than the device display
     * have no exposed screen origin, so their frame coordinates cannot safely drive screen gestures.
     */
    private fun onScreenGeometryChanged() {
        synchronized(recordingLock) {
            val scope = processingScope ?: return
            if (isRecordingStopPending) return

            Log.d(TAG, "onScreenGeometryChanged")
            val revision = geometryRevision.incrementAndGet()
            orientationChangeJob?.cancel()
            val job = scope.launch(start = CoroutineStart.LAZY) { applyScreenGeometryChange(revision) }
            orientationChangeJob = job
            job.start()
        }
    }

    private suspend fun applyScreenGeometryChange(revision: Long) {
        delay(ORIENTATION_CHANGE_DEBOUNCE_MS.milliseconds)
        if (displayRecorder.isCaptureAreaIncompatible()) {
            delay(CAPTURE_MISMATCH_GRACE_MS.milliseconds)
            if (displayRecorder.isCaptureAreaIncompatible()) {
                synchronized(recordingLock) {
                    if (revision != geometryRevision.get() || isRecordingStopPending) return
                    Log.w(TAG, "Captured content size does not match display size")
                    _needsEntireScreenCapture.value = true
                    stopScreenRecord()
                }
                return
            }
        }

        recordingStartJob?.join()
        val stateAfterSetup = _state.first {
            it != DetectorState.STARTING_DETECTION && it != DetectorState.STOPPING_DETECTION
        }
        if (stateAfterSetup != DetectorState.DETECTING && stateAfterSetup != DetectorState.RECORDING) return

        val processing = synchronized(recordingLock) {
            if (_state.value == DetectorState.DETECTING && !isRecordingStopPending) {
                processingJob?.also { orientationChangeRequested = true }
            } else null
        }
        if (processing != null) {
            // Let the current frame finish before changing its coordinate system.
            try {
                processing.join()
            } finally {
                orientationChangeRequested = false
            }
            debuggingListener.onEventsProcessingCancelled()
        }

        val geometryUpdated = attemptCaptureStep("apply the new capture geometry") {
            val physicalDisplaySize = displayConfigManager.displayConfig.sizePx
            displayRecorder.resizeDisplay(
                displaySize = scalingManager.refreshScaling(),
                sourceDisplaySize = physicalDisplaySize,
            )
            currentCoroutineContext().ensureActive()
            scenarioProcessor?.onCaptureGeometryChanged()
        }
        synchronized(recordingLock) {
            if (revision != geometryRevision.get() || isRecordingStopPending) return
            if (!geometryUpdated) {
                stopScreenRecord()
                return
            }

            appliedGeometryRevision = revision
            if (_state.value == DetectorState.DETECTING) {
                processingScope?.launchProcessingJob { processScreenImages() }
            }
        }
    }

    /**
     * Stop the screen detection started with [startDetection].
     *
     * After a call to this method, the events provided in the start method will no longer be checked on the current
     * image. Note that this will not stop the screen recording, you should still call [stopScreenRecord] to completely
     * release the [DetectorEngine] resources.
     */
    internal fun stopDetection() {
        synchronized(recordingLock) {
            if (processingShutdownJob?.isCompleted == false) return
            val scope = processingScope ?: return
            val stopJob = scope.launch(start = CoroutineStart.LAZY) { finishDetectionStop() }
            processingShutdownJob = stopJob
            while (true) {
                val previous = _state.value
                if (previous != DetectorState.DETECTING && previous != DetectorState.STARTING_DETECTION) {
                    Log.w(TAG, "stopDetection: detection is not started.")
                    processingShutdownJob = null
                    stopJob.cancel()
                    return
                }
                if (_state.compareAndSet(previous, DetectorState.STOPPING_DETECTION)) break
            }
            _detectionStopSequence.update { it + 1 }
            processingJob?.cancel()
            stopJob.start()
        }
    }

    private suspend fun finishDetectionStop() {
        Log.i(TAG, "stopDetection")

        releaseProcessingResources()
        val displayRestored = attemptCaptureStep("restore capture size") {
            displayRecorder.resizeDisplay(displayConfigManager.displayConfig.sizePx)
        }
        resetBitmapCache()

        synchronized(recordingLock) {
            processingShutdownJob = null
            if (!isRecordingStopPending) {
                if (displayRestored) _state.compareAndSet(DetectorState.STOPPING_DETECTION, DetectorState.RECORDING)
                else stopScreenRecord()
            }
        }
    }

    /**
     * Stop the screen recording and the detection, if any.
     *
     * First, calls [stopDetection] if the detection was active. Then, stop the screen recording and release any related
     * resources.
     */
    internal fun stopScreenRecord() {
        synchronized(recordingLock) {
            if (_state.value == DetectorState.CREATED || isRecordingStopPending) return
            val scope = processingScope ?: return
            val stopJob = scope.launch(start = CoroutineStart.LAZY) { finishRecordingStop() }
            recordingStopJob = stopJob

            if (_state.value == DetectorState.DETECTING || _state.value == DetectorState.STARTING_DETECTION) stopDetection()
            Log.i(TAG, "stopScreenRecord")
            _state.value = DetectorState.TRANSITIONING
            stopJob.start()
        }
    }

    private suspend fun finishRecordingStop() {
        try {
            recordingStartJob?.join()
            recordingStartJob = null
            processingShutdownJob?.join()
            releaseProcessingResources()

            attemptCaptureStep("detach the display listener") {
                displayConfigManager.removeDisplayGeometryListener(displayGeometryListener)
            }
            orientationChangeJob?.cancelAndJoin()
            orientationChangeJob = null
            orientationChangeRequested = false
            attemptCaptureStep("stop the projection") { displayRecorder.stopProjection() }
            appliedGeometryRevision = geometryRevision.get()
            resetBitmapCache()
        } finally {
            synchronized(recordingLock) {
                val stoppedScope = processingScope
                processingScope = null
                recordingStopJob = null
                _state.value = DetectorState.CREATED
                stoppedScope?.cancel()
            }
        }
    }

    private suspend fun releaseProcessingResources() {
        processingJob?.cancelAndJoin()
        processingJob = null
        attemptCaptureStep("close the image detector") { imageDetector?.close() }
        imageDetector = null
        attemptCaptureStep("end scenario processing") { scenarioProcessor?.onScenarioEnd() }
        scenarioProcessor = null
        attemptCaptureStep("finish timing the debug report") {
            activeDebugReportTimingListener?.onReportSessionEnded(
                sessionDurationNs = debugReportSessionStartNs?.let { sessionStartNs ->
                    (SystemClock.elapsedRealtimeNanos() - sessionStartNs).coerceAtLeast(0L)
                } ?: 0L,
            )
        }
        if (debugSessionStarted) attemptCaptureStep("end the debug session") { debuggingListener.onSessionEnded() }
        debugSessionStarted = false
        activeDebugReportTimingListener = null
        debugReportSessionStartNs = null
        attemptCaptureStep("reset capture scaling") { scalingManager.stopScaling() }
        minProcessingDurationNs = DEFAULT_MIN_PROCESSING_DURATION_NS
        isExecutionLimiterEnabled = false
        releaseProcessingOwner()
    }

    private fun releaseProcessingOwner() {
        val release = onProcessingReleased ?: return
        onProcessingReleased = null
        attemptCaptureStep("release the scenario image references", release)
    }

    private fun resetBitmapCache() {
        attemptCaptureStep("clear detection bitmaps") { bitmapRepository.clearCache() }
        attemptCaptureStep("reset the bitmap cache size") { bitmapRepository.resetCacheSize() }
    }

    private inline fun attemptCaptureStep(description: String, action: () -> Unit): Boolean = try {
        action()
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.e(TAG, "Could not $description", error)
        false
    }

    private fun isReadyToProcessFrame(): Boolean =
        appliedGeometryRevision == geometryRevision.get() && displayRecorder.isCaptureGeometryReady()

    /** Process the latest images provided by the [DisplayRecorder]. */
    private suspend fun processScreenImages() {
        currentCoroutineContext().ensureActive()
        if (_state.value == DetectorState.STARTING_DETECTION &&
            !_state.compareAndSet(DetectorState.STARTING_DETECTION, DetectorState.DETECTING)) return
        if (_state.value != DetectorState.DETECTING) return

        var processingDurationNs: Long
        while (currentCoroutineContext().isActive && !orientationChangeRequested) {
            if (!isReadyToProcessFrame()) {
                delay(NO_IMAGE_DELAY_MS.milliseconds)
                continue
            }
            displayRecorder.acquireLatestBitmap()?.let { screenFrame ->
                if (!isReadyToProcessFrame()) return@let
                processingDurationNs = measureNanoTime {
                    scenarioProcessor?.process(screenFrame)
                }
                activeDebugReportTimingListener?.onDetectionLoopProcessed(processingDurationNs)

                // Avoid looping infinitely to quickly for nothing.
                if (processingDurationNs < minProcessingDurationNs) {
                    val limiterDelayMs = max(
                        a = 1,
                        b = (minProcessingDurationNs - processingDurationNs) / ONE_MILLISECOND_IN_NANO,
                    )
                    delayProcessingLoop(
                        delayMs = limiterDelayMs,
                        timingListener = activeDebugReportTimingListener,
                        isExecutionLimiterEnabled = isExecutionLimiterEnabled,
                    )
                }

            } ?: delay(NO_IMAGE_DELAY_MS.milliseconds)
        }
    }

    private fun CoroutineScope.launchProcessingJob(block: suspend CoroutineScope.() -> Unit) {
        val job = newProcessingJob(block)
        processingJob = job
        job.start()
    }

    /** Create a lazy job so its owner can publish it before any work starts. */
    private fun CoroutineScope.newProcessingJob(block: suspend CoroutineScope.() -> Unit): Job =
        launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Detection failed", error)
                if (_state.value == DetectorState.STARTING_DETECTION || _state.value == DetectorState.DETECTING) {
                    stopDetection()
                }
            }
        }

    /**
     * Size of the bitmaps accessed on each detection loop: all image conditions at their scaled size, and the screen
     * capture. The capture is counted twice, as a screen rotation creates a new one with swapped dimensions.
     */
    private fun computeDetectionBitmapsBytes(scaledScreenSize: Point, screenEvents: List<ScreenEvent>): Long {
        val conditionsBytes = screenEvents
            .flatMap { event -> event.conditions }
            .filterIsInstance<ScreenCondition.Image>()
            .mapNotNull { condition ->
                val imageArea = (scalingManager.getScreenConditionScalingInfo(condition)
                        as? ScreenConditionScalingInfo.Image)?.imageArea ?: return@mapNotNull null
                Triple(condition.path, imageArea.width(), imageArea.height())
            }
            .distinct()
            .sumOf { (_, width, height) -> width.toArgbBytes(height) }

        return conditionsBytes + 2 * scaledScreenSize.x.toArgbBytes(scaledScreenSize.y)
    }
}

/** Wait between processing loops and report only delays caused by the user-configured Execution Limiter. */
internal suspend fun delayProcessingLoop(
    delayMs: Long,
    timingListener: DebugReportTimingListener?,
    isExecutionLimiterEnabled: Boolean,
    elapsedRealtimeNanos: () -> Long = SystemClock::elapsedRealtimeNanos,
    delayBlock: suspend (Long) -> Unit = { durationMs -> delay(durationMs.milliseconds) },
) {
    if (timingListener == null || !isExecutionLimiterEnabled) {
        delayBlock(delayMs)
        return
    }

    val startTimestampNs = elapsedRealtimeNanos()
    try {
        delayBlock(delayMs)
    } finally {
        timingListener.onExecutionLimiterWaited(elapsedRealtimeNanos() - startTimestampNs)
    }
}

private fun Int.toArgbBytes(height: Int): Long = toLong() * height * 4

/** The different states of the [DetectorEngine]. */
internal enum class DetectorState {
    /** The engine is created and ready to be used. */
    CREATED,
    /**
     * The engine is transitioning between two states.
     * During this state, all call to the engine will be ignored.
     */
    TRANSITIONING,
    /** Detector setup is running and may be canceled by a pause request. */
    STARTING_DETECTION,
    /** Detector cleanup must finish before another start. */
    STOPPING_DETECTION,
    /** The screen is being recorded. */
    RECORDING,
    /** The screen is being recorded and the detection is running. */
    DETECTING,
    /** The native lib can't be loaded and the detection can't be used. */
    ERROR_NATIVE_DETECTOR_LIB_NOT_FOUND,
    /** The text detection models required for this scenario are not found. */
    ERROR_OCR_MODEL_NOT_FOUND,
    /** The device's GPU driver can't expose screen capture buffers for CPU access. */
    ERROR_SCREEN_IMAGE_CAPTURE_FAILED,
}

/**
 * Waiting delay after getting a null image.
 * This is to avoid spamming when there is no image.
 */
private const val NO_IMAGE_DELAY_MS = 20L
/** Debounce delay for orientation changes, to avoid restarting detection on every intermediate rotation event. */
private const val ORIENTATION_CHANGE_DEBOUNCE_MS = 100L
// Display metrics and capture dimensions can update separately during an app transition.
private const val CAPTURE_MISMATCH_GRACE_MS = 1_000L

/** The value of 1 second in nanoseconds. */
private const val ONE_SECOND_IN_NANO = 1000000000L
/** The value of 1 milliseconds  in nanoseconds.*/
private const val ONE_MILLISECOND_IN_NANO = 1000000L
/** The default minimal processing duration in nanoseconds. */
private const val DEFAULT_MIN_PROCESSING_DURATION_NS = ONE_MILLISECOND_IN_NANO

/** Tag for logs. */
private const val TAG = "DetectorEngine"
