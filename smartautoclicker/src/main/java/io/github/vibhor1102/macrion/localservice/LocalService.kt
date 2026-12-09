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
package io.github.vibhor1102.macrion.localservice

import io.github.vibhor1102.macrion.core.advanced.engine.AdvancedEngine
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedExecutionState
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectLoadResult
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedScript
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedStopReason
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedTemplateProvider
import io.github.vibhor1102.macrion.core.advanced.project.AdvancedProjectRepository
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
import io.github.vibhor1102.macrion.feature.smart.config.ui.mainmenu.MainMenu
import io.github.vibhor1102.macrion.feature.dumb.config.ui.DumbMainMenu
import io.github.vibhor1102.macrion.feature.notifications.ServiceNotificationController
import io.github.vibhor1102.macrion.feature.notifications.ServiceNotificationListener
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.switcher.ScenarioSwitchDialog

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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
    private val advancedEngine: AdvancedEngine? = null,
    private val advancedProjectRepository: AdvancedProjectRepository? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : LocalAccessibilityService {

    /** Scope for this LocalService. */
    private val serviceScope: CoroutineScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    /** Coroutine job for the delayed start of engine & ui. */
    private var startJob: Job? = null
    /** Changes for every service start so stale picker work cannot affect a later session. */
    private var nextServiceSessionId: Long = 0L

    private val smartPlayback = SmartPlaybackCoordinator(
        context = context,
        scope = serviceScope,
        processing = smartProcessingRepository,
        debugging = debuggingRepository,
        overlays = overlayManager,
        activeSessionId = ::activeSmartSessionId,
    )

    private val smartScenarioSwitcher: SmartScenarioSwitcher by lazy {
        SmartScenarioSwitcher(
            smartProcessingRepository = smartProcessingRepository,
            smartRepository = smartRepository,
            activeSmartSessionId = ::activeSmartSessionId,
            scenarioTransitionMutex = smartPlayback.transitionMutex,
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
                override fun onSwitch() = smartPlayback.openSwitcherAfterPause(
                    awaitStartup = { startJob?.join() },
                    openSwitcher = ::openScenarioSwitcher,
                )
                override fun onDismiss() = onNotificationDismissed()
            }
        )
    }

    /** State of this LocalService. */
    @Volatile private var state: LocalServiceState = LocalServiceState(sessionId = 0L)
    /** True if the overlay is started, false if not. */
    internal val isStarted: Boolean
        get() = state.isStarted

    private fun activeSmartSessionId(): Long? =
        state.takeIf { it.isSmartLoaded }?.sessionId

    override fun isSmartScreenRecordActive(): Boolean =
        state.isStarted && state.isSmartLoaded && smartProcessingRepository.isScreenRecordActive()

    override fun getSmartScenarioId(): Long? =
        if (state.isSmartLoaded) smartProcessingRepository.scenarioId.value?.databaseId else null

    override fun getDumbScenarioId(): Long? =
        (state.loadedScenario as? LoadedScenario.Simple)?.scenarioId

    override fun isScenarioRunning(): Boolean =
        dumbEngine.isRunning.value ||
            smartProcessingRepository.isDetectionActive() ||
            advancedEngine?.isActive() == true

    override fun isAdvancedScenarioRunning(): Boolean =
        state.isAdvancedLoaded || advancedEngine?.isActive() == true

    init {
        combine(
            dumbEngine.isRunning,
            smartProcessingRepository.detectionState,
            overlayManager.isStackHidden,
            advancedEngine?.state ?: flowOf(AdvancedExecutionState.Idle),
        ) { dumbIsRunning, smartState, isStackHidden, advancedState ->
            notificationController.updateNotification(
                context,
                isRunning = dumbIsRunning || smartState == DetectionState.DETECTING || advancedState.isActive,
                isMenuVisible = !isStackHidden,
            )
            onScenarioStateChanged()
        }.launchIn(serviceScope)

        overlayManager.backStackTopFlow
            .onEach { onScenarioStateChanged() }
            .launchIn(serviceScope)
    }

    override fun launchDumbScenario(scenarioId: Long): Boolean =
        startScenarioSession(
            scenarioId = scenarioId,
            loadedScenario = LoadedScenario.Simple(scenarioId),
            notification = { null },
        ) { sessionId ->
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
        loadedScenario = LoadedScenario.Smart(scenario.id.databaseId),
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
        val isHomeButtonEnabled = !isTutorial && settingsRepository.isHomeButtonEnabled()
        val mainMenu = MainMenu(
            onStopClicked = { stopScenario(sessionId) },
            onOpenHomeClicked = { stopScenarioAndOpenHome(sessionId) },
            onSwitchScenarioClicked = ::openScenarioSwitcher,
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

        if (autoStart) smartPlayback.requestStart(SmartPlaybackCoordinator.StartMode.AFTER_CAPTURE_GRANT)
    }

    /**
     * Launch an explicit saved [AdvancedProject] by [projectId] under the shared service arbitration
     * and foreground MediaProjection lifecycle. Only user-initiated runs execute project scripts.
     */
    override suspend fun launchAdvancedProject(
        resultCode: Int,
        data: Intent,
        projectId: String,
    ): Boolean = launchAdvancedProject(
        resultCode = resultCode,
        data = data,
        projectId = projectId,
        maxDurationMs = null,
    )

    internal suspend fun launchAdvancedProject(
        resultCode: Int,
        data: Intent,
        projectId: String,
        maxDurationMs: Long? = null,
    ): Boolean {
        val engine = advancedEngine ?: return false
        val repository = advancedProjectRepository ?: return false
        if (!serviceScope.isActive || isStopping || !engine.isQuiescent() || !isCleanForFreshLaunch()) return false

        val loaded = withContext(ioDispatcher) { repository.loadForRun(projectId) }
        if (!serviceScope.isActive) return false
        val success = when (loaded) {
            is AdvancedProjectLoadResult.Success -> loaded
            is AdvancedProjectLoadResult.NotFound -> {
                Log.w(TAG, "Advanced project '${loaded.projectId}' not found")
                return false
            }
            is AdvancedProjectLoadResult.Invalid -> {
                Log.w(TAG, "Advanced project '${loaded.projectId}' is invalid: ${loaded.message}")
                return false
            }
        }
        return launchAdvancedScript(
            resultCode = resultCode,
            data = data,
            script = success.script,
            templateProvider = success.templateProvider,
            maxDurationMs = maxDurationMs,
        )
    }

    /**
     * Launch an Advanced Python automation run under the shared service arbitration and foreground
     * MediaProjection lifecycle. Mutually exclusive with Smart and Simple scenarios.
     */
    internal fun launchAdvancedScript(
        resultCode: Int,
        data: Intent,
        script: AdvancedScript,
        templateProvider: AdvancedTemplateProvider,
        maxDurationMs: Long? = null,
    ): Boolean {
        val engine = advancedEngine ?: return false
        if (!serviceScope.isActive || !engine.isQuiescent()) return false
        return startScenarioSession(
            scenarioId = 0L,
            loadedScenario = LoadedScenario.Advanced(script.id),
            notification = {
                notificationController.createNotification(
                    context = context,
                    scenarioName = script.name,
                    isRunning = true,
                    isMenuVisible = false,
                )
            },
        ) { sessionId ->
            val started = engine.start(
                resultCode = resultCode,
                data = data,
                script = script,
                templateProvider = templateProvider,
                maxDurationMs = maxDurationMs,
                onSessionEnded = { stopScenario(sessionId) },
            )
            if (!started) stopFailedStartup(sessionId)
        }
    }

    private fun startScenarioSession(
        scenarioId: Long,
        loadedScenario: LoadedScenario,
        notification: () -> Notification?,
        start: suspend (sessionId: Long) -> Unit,
    ): Boolean {
        if (!serviceScope.isActive || isStopping || !isCleanForFreshLaunch()) return false

        val sessionId = ++nextServiceSessionId
        // Publish the selection before either engine starts, including during delayed Simple setup.
        state = LocalServiceState(
            sessionId = sessionId,
            loadedScenario = loadedScenario,
        )
        try {
            onStart(scenarioId, loadedScenario is LoadedScenario.Smart, notification())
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
            hasAdvancedSession = advancedEngine?.isActive() == true,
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

                smartPlayback.cancelPendingStart()
                val outcome = smartScenarioSwitcher.switchTo(scenario, pauseDetection = smartPlayback::pauseForScenarioSwitch)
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
            smartPlayback.cancelPendingRequests()
            cleanupStep("publish stopped scenario state", onScenarioStateChanged)

            startJob?.cancelAndJoin()
            startJob = null

            advancedEngine?.stopAndAwait(AdvancedStopReason.HOST_TEARDOWN)
            releaseScenarioEnginesAndOverlay()
            if (closedScenario is LoadedScenario.Smart) notifySmartScenarioClosed(closedScenario.scenarioId)
            cleanupStep("release service resources", onStop)
            cleanupStep("release foreground notification") { notificationController.destroyNotification() }

            return withTimeoutOrNull(SCENARIO_STOP_TIMEOUT_MS) {
                combine(
                    smartProcessingRepository.detectionState,
                    overlayManager.backStackTopFlow,
                    advancedEngine?.state ?: flowOf(AdvancedExecutionState.Idle),
                ) { detectionState, topOverlay, advancedState ->
                    detectionState == DetectionState.INACTIVE && topOverlay == null && !advancedState.isActive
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
            smartProcessingRepository.isScreenRecordActive() || dumbEngine.isInitialized() ||
            advancedEngine?.isActive() == true

        state = LocalServiceState(sessionId = ++nextServiceSessionId)
        startJob?.cancel()
        startJob = null
        smartPlayback.cancelPendingRequests()

        try {
            cleanupStep("stop Advanced processing") { advancedEngine?.stopNowForAccessibilityLoss() }
            releaseScenarioEnginesAndOverlay()
            cleanupStep("release foreground notification") { notificationController.destroyNotification() }
            if (hadSession) cleanupStep("release service resources", onAccessibilityLoss)
            cleanupStep("publish stopped scenario state", onScenarioStateChanged)
        } finally {
            serviceScope.cancel()
        }
    }

    private fun releaseScenarioEnginesAndOverlay() {
        cleanupStep("stop Advanced processing") { advancedEngine?.stop(AdvancedStopReason.HOST_TEARDOWN) }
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
            when {
                state.isSmartLoaded && !smartProcessingRepository.isDetectionActive() ->
                    smartPlayback.requestStart(SmartPlaybackCoordinator.StartMode.NOTIFICATION)
                state.isSimpleLoaded && !dumbEngine.isRunning.value ->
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

            when {
                state.isSmartLoaded -> smartPlayback.requestStart(SmartPlaybackCoordinator.StartMode.VISIBLE_ROOT)
                state.isSimpleLoaded -> dumbEngine.startDumbScenario()
            }
        }
    }

    private fun pause() {
        val sessionId = state.sessionId
        serviceScope.launch {
            if (state.sessionId != sessionId) return@launch
            smartPlayback.cancelPendingStart()
            when {
                state.isAdvancedLoaded -> stopScenario(sessionId)
                dumbEngine.isRunning.value -> dumbEngine.stopDumbScenario()
                smartProcessingRepository.isDetectionActive() -> smartProcessingRepository.stopDetection()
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
    hasAdvancedSession: Boolean = false,
): Boolean = !isServiceStarted && isOverlayStackEmpty && !isScreenRecordActive &&
    !hasSmartScenario && !hasDumbScenario && !hasAdvancedSession

private data class LocalServiceState(
    val sessionId: Long,
    val loadedScenario: LoadedScenario? = null,
) {
    val isStarted: Boolean get() = loadedScenario != null
    val isSmartLoaded: Boolean get() = loadedScenario is LoadedScenario.Smart
    val isSimpleLoaded: Boolean get() = loadedScenario is LoadedScenario.Simple
    val isAdvancedLoaded: Boolean get() = loadedScenario is LoadedScenario.Advanced
}

private sealed interface LoadedScenario {
    data class Smart(val scenarioId: Long) : LoadedScenario
    data class Simple(val scenarioId: Long) : LoadedScenario
    data class Advanced(val scriptId: String) : LoadedScenario
}
