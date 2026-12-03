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
package io.github.vibhor1102.macrion.localservice

import io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics
import io.github.vibhor1102.macrion.core.base.identifier.Identifier

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.util.Log
import android.view.KeyEvent

import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.session.domain.LocalAccessibilityService
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.core.processing.domain.model.ScenarioSwitchResult
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.starters.isRequestingNotificationPermission
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.starters.requestScreenCapture
import io.github.vibhor1102.macrion.feature.smart.config.ui.mainmenu.MainMenu
import io.github.vibhor1102.macrion.feature.dumb.config.ui.DumbMainMenu
import io.github.vibhor1102.macrion.feature.notifications.ServiceNotificationController
import io.github.vibhor1102.macrion.feature.notifications.ServiceNotificationListener
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.switcher.ScenarioSwitchDialog

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionPhase

class LocalService(
    private val context: Context,
    private val overlayManager: OverlayManager,
    private val appComponentsProvider: AppComponentsProvider,
    private val settingsRepository: SettingsRepository,
    private val smartRepository: IRepository,
    private val simpleRepository: IDumbRepository,
    private val smartProcessingRepository: SmartProcessingRepository,
    private val dumbEngine: DumbEngine,
    private val tutorialRepository: TutorialRepository,
    private val debuggingRepository: DebuggingRepository,
    private val onStart: (scenarioId: Long, isSmart: Boolean, foregroundNotification: Notification?) -> Unit,
    private val onScenarioChanged: (scenarioId: Long, isSmart: Boolean) -> Unit,
    private val onScenarioStateChanged: () -> Unit,
    private val onStop: () -> Unit,
    private val onAccessibilityLoss: () -> Unit,
) : LocalAccessibilityService {

    /** Scope for this LocalService. */
    private val serviceScope: CoroutineScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    /** Coroutine job for the delayed start of engine & ui. */
    private var startJob: Job? = null
    /** Smart playback requested through the service, including while capture is being set up. */
    private var smartPlaybackStartJob: Job? = null
    /** Prevents repeated notification taps from opening multiple switcher pickers during pause settling. */
    private var scenarioSwitcherOpeningJob: Job? = null
    /** Serializes a scenario switch against starting detection for the same Smart service session. */
    private val smartScenarioTransitionMutex = Mutex()
    /** Changes for every service start so stale picker work cannot affect a later session. */
    private var nextServiceSessionId: Long = 0L

    private val smartScenarioSwitcher: SmartScenarioSwitcher by lazy {
        SmartScenarioSwitcher(
            smartProcessingRepository = smartProcessingRepository,
            smartRepository = smartRepository,
            activeSmartSessionId = { state.takeIf { it.isStarted && it.isSmartLoaded }?.sessionId },
            scenarioTransitionMutex = smartScenarioTransitionMutex,
            onScenarioChanged = ::synchronizeScenarioChanged,
        )
    }
    private val scenarioChangeMutex = Mutex()
    private var isStopping = false

    /** Controls the notifications for the foreground service. */
    private val notificationController: ServiceNotificationController by lazy {
        ServiceNotificationController(
            context = context,
            appComponentsProvider = appComponentsProvider,
            settingsRepository = settingsRepository,
            listener = object : ServiceNotificationListener {
                override fun onPlay() = play()
                override fun onPause()= pause()
                override fun onShow() = showMenu()
                override fun onHide() = hideMenu()
                override fun onStop() = stopScenario()
                override fun onSwitch() = openScenarioSwitcherAfterPause()
                override fun onDismiss() = onNotificationDismissed()
            }
        )
    }

    /** State of this LocalService. */
    @Volatile private var state: LocalServiceState = LocalServiceState(sessionId = 0L)
    /** True if the overlay is started, false if not. */
    internal val isStarted: Boolean
        get() = state.isStarted

    override fun isSmartScreenRecordActive(): Boolean =
        state.isStarted && state.isSmartLoaded && smartProcessingRepository.isScreenRecordActive()

    override fun getSmartScenarioId(): Long? =
        if (state.isSmartLoaded) smartProcessingRepository.scenarioId.value?.databaseId else null

    override fun getDumbScenarioId(): Long? =
        (state.loadedScenario as? LoadedScenario.Simple)?.scenarioId

    override fun isScenarioRunning(): Boolean =
        dumbEngine.isRunning.value || smartProcessingRepository.isDetectionActive()

    init {
        combine(
            dumbEngine.isRunning,
            smartProcessingRepository.detectionState,
            overlayManager.isStackHidden,
        ) { dumbIsRunning, smartState, isStackHidden ->
            notificationController.updateNotification(
                context,
                isRunning = dumbIsRunning || smartState == DetectionState.DETECTING,
                isMenuVisible = !isStackHidden,
            )
            onScenarioStateChanged()
        }.launchIn(serviceScope)

        overlayManager.backStackTopFlow
            .onEach { onScenarioStateChanged() }
            .launchIn(serviceScope)
    }

    override fun launchDumbScenario(scenarioId: Long): Boolean =
        startScenarioSession(scenarioId, isSmart = false, notification = { null }) { sessionId ->
            delay(500)
            if (!simpleScenarioExists(scenarioId)) {
                stopFailedStartup(sessionId)
                return@startScenarioSession
            }
            currentCoroutineContext().ensureActive()

            val menu = DumbMainMenu(
                dumbScenarioId = Identifier(databaseId = scenarioId),
                shouldConfirmStop = settingsRepository::isStopConfirmationEnabled,
                onStopClicked = { stopScenario(sessionId) },
            )
            if (!overlayManager.navigateToRoot(context, menu)) {
                stopFailedStartup(sessionId)
                return@startScenarioSession
            }
            dumbEngine.init(scenarioId)
            cleanupStep("remember the loaded Simple scenario") { onScenarioChanged(scenarioId, false) }
        }

    private suspend fun simpleScenarioExists(scenarioId: Long): Boolean = try {
        simpleRepository.getScenarioName(scenarioId) != null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w(TAG, "Could not look up Simple scenario $scenarioId", error)
        false
    }

    /**
     * Start the overlay UI and instantiates the detection objects.
     *
     * This requires the media projection permission code and its data intent, they both can be retrieved using the
     * results of the activity intent provided by [MediaProjectionManager.createScreenCaptureIntent] (this Intent
     * shows the dialog warning about screen recording privacy).
     *
     * @param resultCode the result code provided by the screen capture intent activity result callback
     * [android.app.Activity.onActivityResult]
     * @param data the data intent provided by the screen capture intent activity result callback
     * [android.app.Activity.onActivityResult]
     * @param scenario the identifier of the scenario of clicks to be used for detection.
     */
    override fun launchSmartScenario(
        resultCode: Int,
        data: Intent,
        scenario: Scenario,
        autoStart: Boolean,
    ): Boolean = startScenarioSession(
        scenarioId = scenario.id.databaseId,
        isSmart = true,
        notification = {
            notificationController.createNotification(
                context = context,
                scenarioName = scenario.name,
                isRunning = false,
                isMenuVisible = true,
            )
        },
    ) { sessionId ->
        val isTutorial = tutorialRepository.isTutorialStarted()
        val isScenarioSwitcherEnabled = !isTutorial && settingsRepository.isScenarioSwitcherEnabled()
        val isHomeButtonEnabled = !isTutorial && settingsRepository.isHomeButtonEnabled()
        val mainMenu = MainMenu(
            onStopClicked = { stopScenario(sessionId) },
            onOpenHomeClicked = { stopScenarioAndOpenHome(sessionId) },
            onSwitchScenarioClicked = ::openScenarioSwitcher,
            isSwitchButtonInitiallyVisible = isScenarioSwitcherEnabled,
            isHomeButtonInitiallyVisible = isHomeButtonEnabled,
            shouldConfirmStop = settingsRepository::isStopConfirmationEnabled,
        )

        smartProcessingRepository.setScenarioId(scenario.id, markAsUsed = true)

        if (!overlayManager.navigateToRoot(context, mainMenu)) {
            stopFailedStartup(sessionId)
            return@startScenarioSession
        }

        smartProcessingRepository.startScreenRecord(
            resultCode = resultCode,
            data = data,
        )

        if (autoStart) startSmartScenario(onlyIfRootVisible = true, requestCaptureIfInactive = false)
    }

    private fun startScenarioSession(
        scenarioId: Long,
        isSmart: Boolean,
        notification: () -> Notification?,
        start: suspend (sessionId: Long) -> Unit,
    ): Boolean {
        if (isStopping || !isCleanForFreshLaunch()) return false

        val sessionId = ++nextServiceSessionId
        // Publish the selection before either engine starts, including during delayed Simple setup.
        state = LocalServiceState(
            sessionId = sessionId,
            loadedScenario = if (isSmart) LoadedScenario.Smart(scenarioId) else LoadedScenario.Simple(scenarioId),
        )
        try {
            onStart(scenarioId, isSmart, notification())
        } catch (cancelled: CancellationException) {
            stopFailedStartup(sessionId)
            throw cancelled
        } catch (error: Exception) {
            Log.e(TAG, "Could not prepare the scenario session", error)
            stopFailedStartup(sessionId)
            return false
        }

        startJob = serviceScope.launch {
            try {
                start(sessionId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Could not start the scenario session", error)
                stopFailedStartup(sessionId)
            }
        }
        return true
    }

    private fun isCleanForFreshLaunch(): Boolean =
        canLaunchFreshScenario(
            isServiceStarted = state.isStarted,
            isOverlayStackEmpty = overlayManager.isEmpty(),
            isScreenRecordActive = !smartProcessingRepository.isFullyStopped(),
            hasSmartScenario = smartProcessingRepository.scenarioId.value != null,
            hasDumbScenario = dumbEngine.isInitialized(),
        )

    override fun stopScenario() = stopScenario(state.sessionId)

    private fun stopScenario(sessionId: Long) = enqueueStop { state.sessionId == sessionId }

    override fun stopScenarioIfLoaded(scenarioId: Long, isSmart: Boolean) {
        val selected = if (isSmart) LoadedScenario.Smart(scenarioId) else LoadedScenario.Simple(scenarioId)
        val current = state
        if (current.loadedScenario != selected) return
        enqueueStop { state == current }
    }

    override fun stopScenarioAfterPendingChanges() = enqueueStop { true }

    private fun enqueueStop(canStop: () -> Boolean) {
        CrashDiagnostics.record(CrashDiagnostics.Event.SCENARIO_STOP_REQUESTED)
        serviceScope.launch {
            scenarioChangeMutex.withLock {
                if (canStop()) stopAndWait()
            }
        }
    }

    private fun stopFailedStartup(sessionId: Long) {
        serviceScope.launch {
            scenarioChangeMutex.withLock {
                if (state.sessionId == sessionId) stopAndWait()
            }
        }
    }

    private fun stopScenarioAndOpenHome(sessionId: Long) {
        serviceScope.launch {
            scenarioChangeMutex.withLock {
                if (state.sessionId != sessionId) return@withLock
                stopAndWait()
                context.startActivity(Intent().apply {
                    component = appComponentsProvider.scenarioActivityComponentName
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                })
            }
        }
    }

    override fun replaceDumbScenario(scenarioId: Long) {
        serviceScope.launch {
            scenarioChangeMutex.withLock {
                if (!simpleScenarioExists(scenarioId)) return@withLock
                currentCoroutineContext().ensureActive()
                if (stopAndWait()) launchDumbScenario(scenarioId)
            }
        }
    }

    override fun replaceSmartScenario(
        resultCode: Int,
        data: Intent,
        scenarioId: Long,
        autoStart: Boolean,
    ): Job = serviceScope.launch {
        scenarioChangeMutex.withLock {
            // Consent can outlive the scenario the caller originally resolved.
            val scenario = try {
                smartRepository.getScenario(scenarioId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "Could not look up Smart scenario $scenarioId", error)
                null
            } ?: return@withLock

            currentCoroutineContext().ensureActive()
            if (stopAndWait()) launchSmartScenario(resultCode, data, scenario, autoStart = autoStart)
        }
    }

    override suspend fun replaceSmartScenarioWithCurrentProjection(scenario: Scenario): Boolean {
        val sessionId = state.sessionId
        val request = serviceScope.async {
            scenarioChangeMutex.withLock {
                if (state.sessionId != sessionId || !isSmartScreenRecordActive()) return@withLock false
                if (smartProcessingRepository.scenarioId.value == scenario.id) return@withLock true

                cancelSmartPlaybackStart()
                val outcome = smartScenarioSwitcher.switchTo(scenario, pauseDetection = ::pauseForScenarioSwitch)
                val handled = outcome == ScenarioSwitchResult.Success || outcome == ScenarioSwitchResult.CurrentScenario
                if (handled && state.sessionId == sessionId && overlayManager.isStackHidden.value) {
                    overlayManager.restoreVisibility()
                }
                handled
            }
        }
        return try {
            request.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            false
        } finally {
            request.cancel()
        }
    }

    private suspend fun stopAndWait(): Boolean {
        if (isCleanForFreshLaunch()) return true
        isStopping = true
        try {
            val closedScenario = state.loadedScenario
            state = state.copy(loadedScenario = null)
            scenarioSwitcherOpeningJob?.cancel()
            scenarioSwitcherOpeningJob = null
            cleanupStep("publish stopped scenario state", onScenarioStateChanged)

            startJob?.cancelAndJoin()
            startJob = null
            cancelSmartPlaybackStart()

            releaseScenarioEnginesAndOverlay()
            if (closedScenario is LoadedScenario.Smart) notifySmartScenarioClosed(closedScenario.scenarioId)
            cleanupStep("release service resources", onStop)
            cleanupStep("release foreground notification") { notificationController.destroyNotification() }

            return withTimeoutOrNull(SCENARIO_STOP_TIMEOUT_MS) {
                combine(
                    smartProcessingRepository.detectionState,
                    overlayManager.backStackTopFlow,
                ) { detectionState, topOverlay ->
                    detectionState == DetectionState.INACTIVE && topOverlay == null
                }.first { it }
            } == true && isCleanForFreshLaunch()
        } finally {
            isStopping = false
        }
    }

    override fun release() {
        serviceScope.cancel()
    }

    /**
     * Accessibility teardown cannot rely on work launched from [serviceScope], because that scope is released as
     * soon as the system unbind callback returns. Invalidate the session and initiate idempotent resource cleanup
     * synchronously before cancelling the scope.
     */
    override fun shutdownForAccessibilityLoss() {
        val hadSession = state.isStarted || !overlayManager.isEmpty() ||
            smartProcessingRepository.scenarioId.value != null ||
            smartProcessingRepository.isScreenRecordActive() || dumbEngine.isInitialized()

        state = LocalServiceState(sessionId = ++nextServiceSessionId)
        startJob?.cancel()
        startJob = null
        cancelSmartPlaybackStart()
        scenarioSwitcherOpeningJob?.cancel()
        scenarioSwitcherOpeningJob = null

        try {
            releaseScenarioEnginesAndOverlay()
            cleanupStep("release foreground notification") { notificationController.destroyNotification() }
            if (hadSession) cleanupStep("release service resources", onAccessibilityLoss)
            cleanupStep("publish stopped scenario state", onScenarioStateChanged)
        } finally {
            serviceScope.cancel()
        }
    }

    private fun releaseScenarioEnginesAndOverlay() {
        cleanupStep("release Simple processing", dumbEngine::release)
        cleanupStep("close scenario overlays") { overlayManager.closeAll(context) }
        cleanupStep("stop screen capture", smartProcessingRepository::stopScreenRecord)
    }

    private inline fun cleanupStep(description: String, cleanup: () -> Unit) {
        try {
            cleanup()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(TAG, "Could not $description", error)
        }
    }

    internal fun onKeyEvent(event: KeyEvent?): Boolean {
        event ?: return false
        return overlayManager.propagateKeyEvent(event)
    }

    private fun play() {
        val sessionId = state.sessionId
        serviceScope.launch {
            if (state.sessionId != sessionId || !state.isStarted) return@launch
            if (state.isSmartLoaded && !smartProcessingRepository.isDetectionActive()) {
                startSmartScenario()
            } else if (!state.isSmartLoaded && !dumbEngine.isRunning.value) {
                dumbEngine.startDumbScenario()
            }
        }
    }

    /**
     * Runs the loaded scenario only when the root overlay is visible and unobstructed.
     * Locale actions are intentionally ignored in every other state so they cannot disturb
     * a running session or UI containing unsaved user changes.
     */
    override fun runCurrentScenario() {
        val sessionId = state.sessionId
        serviceScope.launch {
            if (state.sessionId != sessionId) return@launch
            if (!canRunCurrentScenario(
                    isLoaded = state.isStarted,
                    isRunning = isScenarioRunning(),
                    isHidden = overlayManager.isOverlayStackHidden(),
                    hasOverlayAboveRoot = overlayManager.hasOverlayAboveRoot(),
                )
            ) return@launch

            if (state.isSmartLoaded) {
                startSmartScenario(onlyIfRootVisible = true)
            } else {
                dumbEngine.startDumbScenario()
            }
        }
    }

    private fun pause() {
        val sessionId = state.sessionId
        serviceScope.launch {
            if (state.sessionId != sessionId) return@launch
            cancelSmartPlaybackStart()
            when {
                dumbEngine.isRunning.value -> dumbEngine.stopDumbScenario()
                smartProcessingRepository.isDetectionActive() -> smartProcessingRepository.stopDetection()
            }
        }
    }

    private fun cancelSmartPlaybackStart() {
        smartPlaybackStartJob?.cancel()
        smartPlaybackStartJob = null
    }

    private fun startSmartScenario(
        onlyIfRootVisible: Boolean = false,
        requestCaptureIfInactive: Boolean = true,
    ) {
        if (smartPlaybackStartJob?.isActive == true) return
        val sessionId = state.sessionId
        CrashDiagnostics.record(CrashDiagnostics.Event.SCENARIO_START_REQUESTED)
        smartPlaybackStartJob = serviceScope.launch {
            // Ignore Play while a switch owns this transition. Starting afterward could silently start detection on a
            // scenario different from the one the user saw when they pressed Play.
            if (!smartScenarioTransitionMutex.tryLock()) return@launch
            try {
                val phase = smartProcessingRepository.detectionPhase.first {
                    it != DetectionPhase.PROJECTION_TRANSITION && it != DetectionPhase.STOPPING
                }
                if (!state.isSmartLoaded || state.sessionId != sessionId ||
                    smartProcessingRepository.isDetectionActive()
                ) return@launch
                if (onlyIfRootVisible &&
                    (overlayManager.isOverlayStackHidden() || overlayManager.hasOverlayAboveRoot())
                ) return@launch

                if (phase == DetectionPhase.INACTIVE && requestCaptureIfInactive) {
                    if (overlayManager.isOverlayStackHidden()) overlayManager.restoreVisibility()
                    overlayManager.requestScreenCapture(context)
                }
                if (phase != DetectionPhase.RECORDING) return@launch

                smartProcessingRepository.startDetection(
                    context = context,
                    liveDebugging = debuggingRepository.isDebugViewEnabled(),
                    generateReport = debuggingRepository.isDebugReportEnabled(),
                )
            } finally {
                smartScenarioTransitionMutex.unlock()
            }
        }
    }

    private fun synchronizeScenarioChanged(scenario: Scenario) {
        val previous = state.loadedScenario as? LoadedScenario.Smart ?: return
        val scenarioId = scenario.id.databaseId
        state = state.copy(loadedScenario = LoadedScenario.Smart(scenarioId))
        if (previous.scenarioId != scenarioId) notifySmartScenarioClosed(previous.scenarioId)

        try {
            notificationController.updateScenarioName(context, scenario.name)
        } catch (error: Exception) {
            if (error !is kotlinx.coroutines.CancellationException) CrashDiagnostics.recordFailure(error)
            Log.w(TAG, "Unable to update the notification after switching scenario", error)
        }
        try {
            onScenarioChanged(scenario.id.databaseId, true)
            onScenarioStateChanged()
        } catch (error: Exception) {
            if (error !is kotlinx.coroutines.CancellationException) CrashDiagnostics.recordFailure(error)
            Log.w(TAG, "Unable to update the quick-settings tile after switching scenario", error)
        }
    }

    private fun notifySmartScenarioClosed(scenarioId: Long) {
        cleanupStep("close the tutorial for the previous scenario") {
            tutorialRepository.onSmartScenarioClosed(scenarioId)
        }
    }

    private fun hideMenu() {
        overlayManager.hideAll()
    }

    private fun showMenu() {
        overlayManager.restoreVisibility()
    }

    private fun openScenarioSwitcherAfterPause() {
        if (scenarioSwitcherOpeningJob?.isActive == true) return

        val sessionId = state.sessionId
        scenarioSwitcherOpeningJob = serviceScope.launch {
            startJob?.join()
            if (state.sessionId != sessionId || !state.isSmartLoaded || overlayManager.isRequestingNotificationPermission()) {
                return@launch
            }

            cancelSmartPlaybackStart()
            if (!pauseForScenarioSwitch()) return@launch
            if (state.sessionId != sessionId || !state.isSmartLoaded ||
                smartProcessingRepository.scenarioId.value == null
            ) return@launch

            openScenarioSwitcher()
        }.also { openingJob ->
            openingJob.invokeOnCompletion {
                if (scenarioSwitcherOpeningJob === openingJob) {
                    scenarioSwitcherOpeningJob = null
                }
            }
        }
    }

    private suspend fun pauseForScenarioSwitch(): Boolean {
        if (smartProcessingRepository.isDetectionActive()) smartProcessingRepository.stopDetection()
        val settledPhase = withTimeoutOrNull(SCENARIO_SWITCHER_PAUSE_TIMEOUT_MS) {
            smartProcessingRepository.detectionPhase.first { phase ->
                phase == DetectionPhase.RECORDING || phase == DetectionPhase.INACTIVE || phase == DetectionPhase.ERROR
            }
        }
        return settledPhase == DetectionPhase.RECORDING
    }

    private fun openScenarioSwitcher() {
        if (!state.isStarted || !state.isSmartLoaded) return
        if (smartProcessingRepository.scenarioId.value == null) return
        if (overlayManager.isRequestingNotificationPermission() ||
            overlayManager.getBackStackTop() is ScenarioSwitchDialog
        ) return

        overlayManager.navigateTo(
            context = context,
            newOverlay = ScenarioSwitchDialog(
                onScenarioSelected = smartScenarioSwitcher::switchTo,
            ),
            hideCurrent = true,
        )
    }

    private fun onNotificationDismissed() {
        if (!state.isStarted) return

        when (determineNotificationDismissAction(
            isOverlayHidden = overlayManager.isOverlayStackHidden(),
            isScenarioRunning = isScenarioRunning(),
            hasOverlayAboveRoot = overlayManager.hasOverlayAboveRoot(),
        )) {
            NotificationDismissAction.DO_NOTHING -> Unit
            NotificationDismissAction.RESTORE_OVERLAY -> showMenu()
            NotificationDismissAction.STOP_SCENARIO -> stopScenario()
        }
    }
}

private const val SCENARIO_SWITCHER_PAUSE_TIMEOUT_MS = 5_000L
private const val SCENARIO_STOP_TIMEOUT_MS = 5_000L
private const val TAG = "LocalService"

internal enum class NotificationDismissAction {
    DO_NOTHING,
    RESTORE_OVERLAY,
    STOP_SCENARIO,
}

internal fun determineNotificationDismissAction(
    isOverlayHidden: Boolean,
    isScenarioRunning: Boolean,
    hasOverlayAboveRoot: Boolean,
): NotificationDismissAction {
    if (!isOverlayHidden) {
        return NotificationDismissAction.DO_NOTHING
    }
    return if (isScenarioRunning || hasOverlayAboveRoot) {
        NotificationDismissAction.RESTORE_OVERLAY
    } else {
        NotificationDismissAction.STOP_SCENARIO
    }
}

internal fun canRunCurrentScenario(
    isLoaded: Boolean,
    isRunning: Boolean,
    isHidden: Boolean,
    hasOverlayAboveRoot: Boolean,
): Boolean = isLoaded && !isRunning && !isHidden && !hasOverlayAboveRoot

internal fun canLaunchFreshScenario(
    isServiceStarted: Boolean,
    isOverlayStackEmpty: Boolean,
    isScreenRecordActive: Boolean,
    hasSmartScenario: Boolean,
    hasDumbScenario: Boolean,
): Boolean = !isServiceStarted && isOverlayStackEmpty && !isScreenRecordActive &&
    !hasSmartScenario && !hasDumbScenario

private data class LocalServiceState(
    val sessionId: Long,
    val loadedScenario: LoadedScenario? = null,
) {
    val isStarted: Boolean get() = loadedScenario != null
    val isSmartLoaded: Boolean get() = loadedScenario is LoadedScenario.Smart
}

private sealed interface LoadedScenario {
    data class Smart(val scenarioId: Long) : LoadedScenario
    data class Simple(val scenarioId: Long) : LoadedScenario
}
