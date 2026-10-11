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

import io.github.vibhor1102.macrion.scenarios.switcher.ScreenScenarioSwitchDialog
import io.github.vibhor1102.macrion.scenarios.switcher.ScreenScenarioChoice
import io.github.vibhor1102.macrion.scenarios.switcher.ScreenScenarioSwitchDependencies
import io.github.vibhor1102.macrion.core.processing.domain.model.ScenarioSwitchResult
import dagger.hilt.EntryPoints
import io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofReservation

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.util.Log
import android.view.KeyEvent

import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.common.accessibility.domain.LocalAccessibilityService
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.feature.smart.config.ui.mainmenu.MainMenu
import io.github.vibhor1102.macrion.feature.dumb.config.ui.DumbMainMenu
import io.github.vibhor1102.macrion.feature.notifications.ServiceNotificationController
import io.github.vibhor1102.macrion.feature.notifications.ServiceNotificationListener
import io.github.vibhor1102.macrion.feature.revenue.IRevenueRepository
import io.github.vibhor1102.macrion.feature.revenue.UserBillingState
import io.github.vibhor1102.macrion.core.domain.IRepository

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

class LocalService(
    private val context: Context,
    private val overlayManager: OverlayManager,
    private val appComponentsProvider: AppComponentsProvider,
    private val settingsRepository: SettingsRepository,
    private val smartRepository: IRepository,
    private val smartProcessingRepository: SmartProcessingRepository,
    private val dumbEngine: DumbEngine,
    private val tutorialRepository: TutorialRepository,
    private val revenueRepository: IRevenueRepository,
    private val debuggingRepository: DebuggingRepository,
    private val onStart: (scenarioId: Long, isSmart: Boolean, foregroundNotification: Notification?) -> Unit,
    private val onScenarioChanged: (scenarioId: Long, isSmart: Boolean) -> Unit,
    private val onScenarioStateChanged: () -> Unit,
    private val onStop: () -> Unit,
    private val onAccessibilityLoss: () -> Unit,
    private val onCaptureTransferred: () -> Unit = onStop,
) : LocalAccessibilityService {

    /** Scope for this LocalService. */
    private val serviceScope: CoroutineScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    /** Coroutine job for the delayed start of engine & ui. */
    private var startJob: Job? = null
    /** Coroutine job for the paywall result upon start from notification. */
    private var paywallResultJob: Job? = null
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
            isServiceAvailable = { state.isStarted && state.isSmartLoaded },
            serviceSessionId = { state.takeIf { it.isStarted && it.isSmartLoaded }?.sessionId },
            scenarioTransitionMutex = smartScenarioTransitionMutex,
            onScenarioChanged = ::synchronizeScenarioChanged,
        )
    }
    private val scenarioChangeMutex = Mutex()
    /** Updated before the delayed Dumb-engine setup, so external launches always see the active selection. */
    private var loadedDumbScenarioId: Long? = null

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
    private var state: LocalServiceState = LocalServiceState(isStarted = false, isSmartLoaded = false, sessionId = 0L)
    /** True if the overlay is started, false if not. */
    internal val isStarted: Boolean
        get() = state.isStarted

    override fun getOverlayContext(): Context = context

    override fun isSmartScreenRecordActive(): Boolean =
        state.isStarted && state.isSmartLoaded && smartProcessingRepository.isScreenRecordActive()

    override fun getSmartScenarioId(): Long? =
        if (state.isSmartLoaded) smartProcessingRepository.getScenarioId()?.databaseId else null

    override fun getDumbScenarioId(): Long? =
        if (state.isStarted && !state.isSmartLoaded) loadedDumbScenarioId else null

    override fun isScenarioRunning(): Boolean =
        dumbEngine.isRunning.value || smartProcessingRepository.isDetectionActive()

    init {
        combine(dumbEngine.isRunning, smartProcessingRepository.detectionState) { dumbIsRunning, smartState ->
            dumbIsRunning || smartState == DetectionState.DETECTING
        }.onEach { isRunning ->
            notificationController.updateNotification(context, isRunning, !overlayManager.isOverlayStackHidden())
            onScenarioStateChanged()
        }.launchIn(serviceScope)

        overlayManager.isStackHidden
            .onEach { isStackHidden ->
                notificationController.updateNotification(
                    context,
                    dumbEngine.isRunning.value || smartProcessingRepository.isRunning(),
                    !isStackHidden
                )
                onScenarioStateChanged()
            }
            .launchIn(serviceScope)

        overlayManager.backStackTopFlow
            .onEach { onScenarioStateChanged() }
            .launchIn(serviceScope)
    }

    override fun launchDumbScenario(dumbScenario: DumbScenario): Boolean {
        if (ScreenProofReservation.isReserved() || !isCleanForFreshLaunch()) return false
        state = LocalServiceState(isStarted = true, isSmartLoaded = false, sessionId = ++nextServiceSessionId)
        loadedDumbScenarioId = dumbScenario.id.databaseId
        onStart(dumbScenario.id.databaseId, false, null)

        startJob = serviceScope.launch {
            delay(500)

            dumbEngine.init(dumbScenario)

            overlayManager.navigateTo(
                context = context,
                newOverlay = DumbMainMenu(
                    dumbScenarioId = dumbScenario.id,
                    shouldConfirmStop = settingsRepository::isStopConfirmationEnabled,
                    onStopClicked = ::stopScenario,
                ),
            )
        }
        return true
    }

    /**
     * Start the overlay UI and instantiates the detection objects.
     *
     * This requires the media projection permission code and its data intent, they both can be retrieved using the
     * results of the activity intent provided by [MediaProjectionManager.createScreenCaptureIntent] (this Intent
     * shows the dialog warning about screen recording privacy). Any attempt to call this method without the
     * correct screen capture intent result will lead to a crash.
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
    ): Boolean {
        return launchSmartScenarioInternal(resultCode, data, scenario, autoStart, false)
    }

    override fun launchSmartScenarioWithCurrentCapture(scenario: Scenario): Boolean =
        launchSmartScenarioInternal(0, Intent(), scenario, false, true)

    private fun launchSmartScenarioInternal(resultCode: Int, data: Intent, scenario: Scenario,
        autoStart: Boolean, useCurrentCapture: Boolean): Boolean {
        if (ScreenProofReservation.isReserved() || !isCleanForFreshLaunch()) return false
        state = LocalServiceState(isStarted = true, isSmartLoaded = true, sessionId = ++nextServiceSessionId)

        onStart(
            scenario.id.databaseId,
            true,
            notificationController.createNotification(
                context = context,
                scenarioName = scenario.name,
                isRunning = false,
                isMenuVisible = true
            )
        )

        startJob = serviceScope.launch {
            val isTutorial = tutorialRepository.isTutorialStarted()
            val isScenarioSwitcherEnabled = !isTutorial && settingsRepository.isScenarioSwitcherEnabled()
            val isHomeButtonEnabled = !isTutorial && settingsRepository.isHomeButtonEnabled()
            val mainMenu = MainMenu(
                onStopClicked = ::stopScenario,
                onOpenHomeClicked = ::openHome,
                onSwitchScenarioClicked = ::openScenarioSwitcher,
                isSwitchButtonInitiallyVisible = isScenarioSwitcherEnabled,
                isHomeButtonInitiallyVisible = isHomeButtonEnabled,
                shouldConfirmStop = settingsRepository::isStopConfirmationEnabled,
            )

            smartProcessingRepository.apply {
                setScenarioId(scenario.id, markAsUsed = true)
                setProjectionErrorHandler { mainMenu.onMediaProjectionLost() }
            }

            overlayManager.navigateTo(
                context = context,
                newOverlay = mainMenu,
            )

            if (useCurrentCapture) smartProcessingRepository.adoptScreenRecord()
            else smartProcessingRepository.startScreenRecord(
                resultCode = resultCode,
                data = data,
            )

            if (autoStart) {
                if (shouldStartPaywall()) startPaywall(onlyIfRootVisible = true)
                else startSmartScenario(onlyIfRootVisible = true)
            }
        }
        return true
    }

    private fun isCleanForFreshLaunch(): Boolean =
        canLaunchFreshScenario(
            isServiceStarted = state.isStarted,
            isOverlayStackEmpty = overlayManager.isEmpty(),
            isScreenRecordActive = !smartProcessingRepository.isFullyStopped(),
            hasSmartScenario = smartProcessingRepository.getScenarioId() != null,
            hasDumbScenario = dumbEngine.isInitialized(),
        )

    override suspend fun selectSmartScenarioFromHome(scenario: Scenario): Boolean? = scenarioChangeMutex.withLock {
        if (!state.isStarted || !state.isSmartLoaded) return@withLock null
        startJob?.join()
        if (getSmartScenarioId() == scenario.id.databaseId) {
            overlayManager.revealLoadedMacro()
            return@withLock true
        }
        if (overlayManager.hasOverlayAboveRoot()) return@withLock false
        if (!isSmartScreenRecordActive()) return@withLock null
        if (!stopDetectionForSelection()) return@withLock false
        val switched = smartScenarioSwitcher.switchTo(scenario) == ScenarioSwitchResult.Success
        if (switched) overlayManager.revealLoadedMacro()
        switched
    }

    override suspend fun selectDumbScenarioFromHome(scenario: DumbScenario): Boolean? = scenarioChangeMutex.withLock {
        if (!state.isStarted) return@withLock null
        startJob?.join()
        if (!state.isSmartLoaded && getDumbScenarioId() == scenario.id.databaseId) {
            overlayManager.revealLoadedMacro()
            return@withLock true
        }
        if (overlayManager.hasOverlayAboveRoot()) return@withLock false
        stopAndWait() && launchDumbScenario(scenario)
    }

    override suspend fun prepareForNewCapture(): Boolean = scenarioChangeMutex.withLock {
        if (overlayManager.hasOverlayAboveRoot()) return@withLock false
        stopAndWait()
    }

    private suspend fun stopDetectionForSelection(): Boolean {
        paywallResultJob?.cancel(); paywallResultJob = null
        smartProcessingRepository.stopDetection()
        return withTimeoutOrNull(SCENARIO_STOP_TIMEOUT_MS) {
            smartProcessingRepository.detectionState.first { it == DetectionState.RECORDING || it == DetectionState.INACTIVE }
        } == DetectionState.RECORDING
    }

    override suspend fun detachSmartScenarioForCaptureTransfer(): Boolean = scenarioChangeMutex.withLock {
        if (!state.isStarted || !state.isSmartLoaded) return@withLock false
        if (overlayManager.hasOverlayAboveRoot() && overlayManager.getBackStackTop() !is ScreenScenarioSwitchDialog)
            return@withLock false
        startJob?.join()
        if (!stopDetectionForSelection()) return@withLock false
        paywallResultJob?.cancel(); paywallResultJob = null
        state = state.copy(isStarted = false, isSmartLoaded = false)
        scenarioSwitcherOpeningJob?.cancel(); scenarioSwitcherOpeningJob = null
        onScenarioStateChanged()
        try {
            overlayManager.closeAll(context)
            check(withTimeoutOrNull(SCENARIO_STOP_TIMEOUT_MS) {
                overlayManager.backStackTopFlow.first { overlayManager.isEmpty() }; true
            } == true) { "The previous overlay did not close." }
            check(smartProcessingRepository.detachScreenRecord()) { "The previous engine did not release capture." }
            true
        } catch (failure: Exception) {
            smartProcessingRepository.stopScreenRecord()
            throw failure
        }
    }

    override fun completeCaptureTransfer() {
        notificationController.destroyNotification()
        onCaptureTransferred()
    }

    override fun stopScenario() {
        if (ScreenProofReservation.isReserved() && !state.isStarted) return
        CrashDiagnostics.record(CrashDiagnostics.Event.SCENARIO_STOP_REQUESTED)
        serviceScope.launch { scenarioChangeMutex.withLock { stopAndWait() } }
    }

    private fun openHome() {
        serviceScope.launch {
            scenarioChangeMutex.withLock {
                context.startActivity(Intent().apply {
                    component = appComponentsProvider.scenarioActivityComponentName
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                })
            }
        }
    }

    override fun replaceDumbScenario(dumbScenario: DumbScenario) {
        serviceScope.launch {
            scenarioChangeMutex.withLock {
                if (stopAndWait()) launchDumbScenario(dumbScenario)
            }
        }
    }

    override fun replaceSmartScenario(
        resultCode: Int,
        data: Intent,
        scenario: Scenario,
        autoStart: Boolean,
    ) {
        serviceScope.launch {
            scenarioChangeMutex.withLock {
                if (stopAndWait()) launchSmartScenario(resultCode, data, scenario, autoStart = autoStart)
            }
        }
    }

    override fun replaceSmartScenarioWithCurrentProjection(scenario: Scenario) {
        serviceScope.launch {
            scenarioChangeMutex.withLock {
                if (!isSmartScreenRecordActive()) return@withLock
                smartProcessingRepository.stopDetection()
                smartScenarioSwitcher.switchTo(scenario)
                if (overlayManager.isStackHidden.value) overlayManager.restoreVisibility()
            }
        }
    }

    private suspend fun stopAndWait(): Boolean {
        if (ScreenProofReservation.isReserved() && !state.isStarted) return false
        if (isCleanForFreshLaunch()) return true
        paywallResultJob?.cancel(); paywallResultJob = null
        state = state.copy(isStarted = false, isSmartLoaded = false)
        scenarioSwitcherOpeningJob?.cancel()
        scenarioSwitcherOpeningJob = null
        loadedDumbScenarioId = null
        onScenarioStateChanged()

        startJob?.join()
        startJob = null

        dumbEngine.release()
        overlayManager.closeAll(context)
        smartProcessingRepository.stopScreenRecord()

        onStop()
        notificationController.destroyNotification()

        return withTimeoutOrNull(SCENARIO_STOP_TIMEOUT_MS) {
            combine(
                smartProcessingRepository.detectionState,
                overlayManager.backStackTopFlow,
            ) { detectionState, topOverlay ->
                detectionState == DetectionState.INACTIVE && topOverlay == null
            }.first { it }
        } == true && isCleanForFreshLaunch()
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
            smartProcessingRepository.getScenarioId() != null ||
            smartProcessingRepository.isScreenRecordActive() || dumbEngine.isInitialized()

        state = state.copy(isStarted = false, isSmartLoaded = false, sessionId = ++nextServiceSessionId)
        startJob?.cancel()
        startJob = null
        paywallResultJob?.cancel()
        paywallResultJob = null
        scenarioSwitcherOpeningJob?.cancel()
        scenarioSwitcherOpeningJob = null
        loadedDumbScenarioId = null

        dumbEngine.release()
        overlayManager.closeAll(context)
        smartProcessingRepository.stopScreenRecord()
        notificationController.destroyNotification()
        if (hadSession) onAccessibilityLoss()
        onScenarioStateChanged()
        serviceScope.cancel()
    }

    internal fun onKeyEvent(event: KeyEvent?): Boolean {
        event ?: return false
        return overlayManager.propagateKeyEvent(event)
    }

    private fun play() {
        if (!state.isStarted || ScreenProofReservation.isReserved()) return
        serviceScope.launch {
            if (state.isSmartLoaded && !smartProcessingRepository.isDetectionActive()) {
                if (shouldStartPaywall()) startPaywall()
                else startSmartScenario()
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
        serviceScope.launch {
            if (!canRunCurrentScenario(
                    isLoaded = state.isStarted,
                    isRunning = isScenarioRunning(),
                    isHidden = overlayManager.isOverlayStackHidden(),
                    hasOverlayAboveRoot = overlayManager.hasOverlayAboveRoot(),
                )
            ) return@launch

            if (state.isSmartLoaded) {
                if (shouldStartPaywall()) startPaywall(onlyIfRootVisible = true)
                else startSmartScenario(onlyIfRootVisible = true)
            } else {
                dumbEngine.startDumbScenario()
            }
        }
    }

    private fun pause() {
        if (!state.isStarted) return
        serviceScope.launch {
            when {
                dumbEngine.isRunning.value -> dumbEngine.stopDumbScenario()
                smartProcessingRepository.isDetectionActive() -> smartProcessingRepository.stopDetection()
            }
        }
    }

    private fun shouldStartPaywall(): Boolean =
        revenueRepository.userBillingState.value == UserBillingState.AD_REQUESTED &&
                !tutorialRepository.isTutorialStarted()

    private fun startPaywall(onlyIfRootVisible: Boolean = false) {
        revenueRepository.startPaywallUiFlow(context)

        paywallResultJob = combine(revenueRepository.isBillingFlowInProgress, revenueRepository.userBillingState) { inProgress, state ->
            if (inProgress) return@combine

            if (state != UserBillingState.AD_REQUESTED) startSmartScenario(onlyIfRootVisible)
            paywallResultJob?.cancel()
            paywallResultJob = null
        }.launchIn(serviceScope)
    }

    private fun startSmartScenario(onlyIfRootVisible: Boolean = false) {
        CrashDiagnostics.record(CrashDiagnostics.Event.SCENARIO_START_REQUESTED)
        serviceScope.launch {
            // Ignore Play while a switch owns this transition. Starting afterward could silently start detection on a
            // scenario different from the one the user saw when they pressed Play.
            if (!smartScenarioTransitionMutex.tryLock()) return@launch
            try {
                if (!state.isSmartLoaded || ScreenProofReservation.isReserved() || smartProcessingRepository.isDetectionActive()) return@launch
                if (onlyIfRootVisible &&
                    (overlayManager.isOverlayStackHidden() || overlayManager.hasOverlayAboveRoot())
                ) return@launch

                smartProcessingRepository.startDetection(
                    context = context,
                    autoStopDuration = revenueRepository.consumeTrial(),
                    liveDebugging = debuggingRepository.isDebugViewEnabled(),
                    generateReport = debuggingRepository.isDebugReportEnabled(),
                )
            } finally {
                smartScenarioTransitionMutex.unlock()
            }
        }
    }

    private fun synchronizeScenarioChanged(scenario: Scenario) {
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

    private fun hideMenu() {
        if (!state.isStarted) return
        overlayManager.hideAll()
    }

    private fun showMenu() {
        if (!state.isStarted) return
        overlayManager.revealLoadedMacro()
    }

    private fun openScenarioSwitcherAfterPause() {
        if (scenarioSwitcherOpeningJob?.isActive == true) return

        scenarioSwitcherOpeningJob = serviceScope.launch {
            startJob?.join()
            if (!state.isStarted || !state.isSmartLoaded) return@launch

            if (smartProcessingRepository.detectionState.first() == DetectionState.DETECTING) {
                smartProcessingRepository.stopDetection()
            }

            val pausedState = withTimeoutOrNull(SCENARIO_SWITCHER_PAUSE_TIMEOUT_MS) {
                smartProcessingRepository.detectionState.first { detectionState ->
                    detectionState == DetectionState.RECORDING || detectionState != DetectionState.DETECTING
                }
            }
            if (pausedState != DetectionState.RECORDING) return@launch
            if (!state.isStarted || !state.isSmartLoaded || smartProcessingRepository.getScenarioId() == null) return@launch

            openScenarioSwitcher()
        }.also { openingJob ->
            openingJob.invokeOnCompletion {
                if (scenarioSwitcherOpeningJob === openingJob) {
                    scenarioSwitcherOpeningJob = null
                }
            }
        }
    }

    private fun openScenarioSwitcher() {
        if (!state.isStarted || !state.isSmartLoaded) return
        if (smartProcessingRepository.getScenarioId() == null) return
        if (overlayManager.getBackStackTop() is ScreenScenarioSwitchDialog) return

        overlayManager.navigateTo(
            context = context,
            newOverlay = ScreenScenarioSwitchDialog(
                "smart:${smartProcessingRepository.getScenarioId()?.databaseId}",
            ) { choice ->
                when (choice) {
                    is ScreenScenarioChoice.Smart ->
                        smartScenarioSwitcher.switchTo(choice.scenario) == ScenarioSwitchResult.Success
                    is ScreenScenarioChoice.Advanced ->
                        EntryPoints.get(context.applicationContext,
                            ScreenScenarioSwitchDependencies::class.java)
                            .loaders().singleOrNull()?.switchFromSmart(context, choice.macro.id) == true
                }
            },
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
    val isStarted: Boolean,
    val isSmartLoaded: Boolean,
    val sessionId: Long,
)
