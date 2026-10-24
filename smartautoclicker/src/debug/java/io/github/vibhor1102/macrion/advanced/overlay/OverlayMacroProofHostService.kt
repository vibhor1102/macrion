/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import io.github.vibhor1102.macrion.advanced.navigation.HomeMacroSelection
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

import io.github.vibhor1102.macrion.scenarios.switcher.ScreenScenarioSwitchDialog
import io.github.vibhor1102.macrion.scenarios.switcher.ScreenScenarioChoice
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofController
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofState
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofStatus
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofCapabilities
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofReservation
import io.github.vibhor1102.macrion.advanced.proof.prepareScreenProofOcrModels
import io.github.vibhor1102.macrion.advanced.proof.screenProofWorkerMetadataJson
import io.github.vibhor1102.macrion.advanced.storage.withReferenceDisplay
import io.github.vibhor1102.macrion.advanced.storage.effectiveReferenceLayout
import io.github.vibhor1102.macrion.advanced.storage.pythonFiles
import io.github.vibhor1102.macrion.advanced.source.AdvancedMacroEditorSession
import io.github.vibhor1102.macrion.advanced.source.PythonSourceAnalyzer
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.advanced.storage.putAdvancedCapturedImageTarget
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.OCRModelsRepository
import io.github.vibhor1102.macrion.core.base.extensions.startForegroundMediaProjectionServiceCompat
import io.github.vibhor1102.macrion.core.common.accessibility.domain.LocalAccessibilityServiceConnection
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import io.github.vibhor1102.macrion.advanced.source.AdvancedScreenTool
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.PositionSelectorMenu
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.util.UUID
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.base.notifications.NotificationIds
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.feature.notifications.ServiceNotificationController
import io.github.vibhor1102.macrion.feature.notifications.ServiceNotificationListener
import io.github.vibhor1102.macrion.localservice.NotificationDismissAction
import io.github.vibhor1102.macrion.localservice.determineNotificationDismissAction
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import javax.inject.Inject

/** Internal alpha: capture/overlay stay loaded while every Play owns a fresh, disposable worker. */
@AndroidEntryPoint
internal class OverlayMacroProofHostService : Service() {
    @Inject lateinit var recorder: DisplayRecorder
    @Inject lateinit var actions: AndroidActionExecutor
    @Inject lateinit var displayConfig: DisplayConfigManager
    @Inject lateinit var accessibilityConnection: LocalAccessibilityServiceConnection
    @Inject lateinit var overlays: OverlayManager
    @Inject lateinit var ocrModelsRepository: OCRModelsRepository
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var appComponentsProvider: AppComponentsProvider

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val nativeDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Macrion-overlay-proof").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val mutableState = MutableStateFlow(OverlayMacroProofState())
    val state: StateFlow<OverlayMacroProofState> = mutableState.asStateFlow()
    private val localBinder = LocalBinder()
    private var active: LoadedSession? = null
    private val homeSelectionMutex = Mutex()
    private var destroyed = false
    private val notifications by lazy {
        ServiceNotificationController(this, settingsRepository, appComponentsProvider,
            object : ServiceNotificationListener {
                override fun onPlay() = play()
                // Advanced currently resumes by starting a fresh run, like the existing Smart engine.
                override fun onPause() = stopRun()
                override fun onShow() = showMenu()
                override fun onHide() = hideMenu()
                override fun onStop() = close()
                override fun onSwitch() = openScenarioSwitcherAfterStop()
                override fun onDismiss() = onNotificationDismissed()
            }, notificationId = NotificationIds.ADVANCED_FOREGROUND_SERVICE_NOTIFICATION_ID)
    }

    inner class LocalBinder : Binder() {
        val service: OverlayMacroProofHostService get() = this@OverlayMacroProofHostService
    }

    override fun onBind(intent: Intent): IBinder = localBinder

    // A launched foreground session owns its lifetime. Unbinding a launcher must not close it.
    override fun onUnbind(intent: Intent?): Boolean = super.onUnbind(intent)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = active
        if (session == null) stopSelf(startId)
        return START_NOT_STICKY
    }

    @MainThread
    fun load(
        resultCode: Int,
        data: Intent,
        readyBitmap: Bitmap,
        doneBitmap: Bitmap,
        targetArea: Rect,
        displaySize: Point,
        reservationOwner: Any,
        macroId: String,
        store: AdvancedMacroStore,
    ) = loadSession(
        resultCode, data, readyBitmap, doneBitmap, targetArea, displaySize, reservationOwner, macroId, store,
        generalOverlay = false,
    )

    /** An Advanced alpha macro is owned by the service and can follow the user into another app. */
    @MainThread
    fun loadGeneral(
        resultCode: Int,
        data: Intent,
        displaySize: Point,
        reservationOwner: Any,
        macroId: String,
        store: AdvancedMacroStore,
    ) = loadSession(
        resultCode, data, null, null, Rect(0, 0, displaySize.x, displaySize.y), displaySize,
        reservationOwner, macroId, store, generalOverlay = true,
    )

    fun loadWithCurrentCapture(size: Point, owner: Any, id: String, store: AdvancedMacroStore): Boolean =
        loadSession(0, Intent(), null, null, Rect(0, 0, size.x, size.y), size, owner, id, store,
            generalOverlay = true, useCurrentCapture = true)

    private fun loadSession(
        resultCode: Int,
        data: Intent,
        readyBitmap: Bitmap?,
        doneBitmap: Bitmap?,
        targetArea: Rect,
        displaySize: Point,
        reservationOwner: Any,
        macroId: String,
        store: AdvancedMacroStore,
        generalOverlay: Boolean,
        useCurrentCapture: Boolean = false,
    ): Boolean {
        if (destroyed || active != null) return false
        if (!ScreenProofReservation.isOwnedBy(reservationOwner)) {
            reportLoadFailure("The display was not reserved; load the macro again.")
            return false
        }
        val unavailable = ScreenProofReservation.unavailableReason(this, ignoreReservation = true)
        if (unavailable != null) {
            ScreenProofReservation.release(reservationOwner)
            reportLoadFailure(unavailable)
            return false
        }

        val session: LoadedSession
        try {
            require(!targetArea.isEmpty && Rect(0, 0, displaySize.x, displaySize.y).contains(targetArea)) {
                "The macro's target area is outside the display."
            }
            session = LoadedSession(reservationOwner, Point(displaySize), Rect(targetArea), macroId, store, generalOverlay)
            if (!generalOverlay) {
                session.ready = checkNotNull(checkNotNull(readyBitmap).copy(Bitmap.Config.ARGB_8888, false))
                try {
                    session.done = checkNotNull(checkNotNull(doneBitmap).copy(Bitmap.Config.ARGB_8888, false))
                } catch (error: Exception) {
                    session.ready?.recycle()
                    throw error
                }
            }
            session.coordinator = OverlayMacroProofRunCoordinator(
                scope,
                snapshot = { withContext(Dispatchers.IO) { store.snapshot(session.macroId) } },
                factory = { document, runAllowed -> createRun(session, document, runAllowed) },
            )
        } catch (error: Exception) {
            ScreenProofReservation.release(reservationOwner)
            reportLoadFailure("Unable to prepare the loaded macro: ${error.message}")
            return false
        }
        active = session
        session.targetVisible.set(generalOverlay || mutableState.value.targetVisible)
        mutableState.value = mutableState.value.copy(
            phase = OverlayMacroProofPhase.LOADING,
            macroId = macroId,
            sessionToken = session.token,
            macroName = "",
            run = PythonWorkerProofState(),
            settingsSaving = false, settingsError = null,
            imageCaptureBusy = false,
            editorOpen = false,
            generalOverlay = generalOverlay,
            targetVisible = session.targetVisible.get(),
            targetAreaValid = true,
            events = listOf("Loading capture and the saved macro's live overlay."),
        )

        try {
            ContextCompat.startForegroundService(this, Intent(this, OverlayMacroProofHostService::class.java))
            startForegroundMediaProjectionServiceCompat(
                NotificationIds.ADVANCED_FOREGROUND_SERVICE_NOTIFICATION_ID,
                notifications.createNotification(this, state.value.macroName, state.value.isRunning, !overlays.isOverlayStackHidden()),
            )
            session.notificationObservation = scope.launch {
                combine(state, overlays.isStackHidden) { current, hidden ->
                    Triple(current.macroName, current.isRunning, !hidden)
                }.distinctUntilChanged().collect { (name, running, visible) ->
                    if (active === session) {
                        notifications.updateScenarioName(this@OverlayMacroProofHostService, name)
                        notifications.updateNotification(this@OverlayMacroProofHostService, running, visible)
                    }
                }
            }
            displayConfig.startMonitoring(this)
            displayConfig.addOrientationListener(session.orientationListener)
            check(displayConfig.displayConfig.sizePx == session.dimensions) { "Display geometry changed before capture started." }
        } catch (error: Exception) {
            finish(session, "Unable to load capture: ${error.message}")
            return true
        }

        session.observation = scope.launch(start = CoroutineStart.LAZY) {
            session.coordinator.state.collect { current ->
                if (active !== session || session.closing) return@collect
                val document = current.document
                if (document != null && session.lastDocument !== document) {
                    session.lastDocument = document
                    updateDocument(document)
                }
                mutableState.value = mutableState.value.copy(run = current.worker)
            }
        }
        session.accessibilityObservation = scope.launch(start = CoroutineStart.LAZY) {
            accessibilityConnection.localServiceFlow.collect { service ->
                if (service == null && active === session && !session.closing) {
                    finish(session, "Macrion's accessibility service disconnected.")
                }
            }
        }
        session.preparation = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val document = withContext(Dispatchers.IO) { store.load(macroId) }
                check(session.allowed.get()) { "The loaded macro session has ended." }
                session.lastDocument = document
                updateDocument(document)
                val stopped: () -> Unit = {
                    scope.launch {
                        if (active === session && !session.closing) finish(session, "Screen capture permission ended.")
                    }
                }
                if (useCurrentCapture) check(recorder.adoptProjection(stopped)) { "Screen capture ended during the switch." }
                else {
                    recorder.startProjection(resultCode, data, stopped)
                    withContext(nativeDispatcher) { recorder.startScreenRecord(session.dimensions) }
                }
                awaitFirstFrame(session)
                check(session.allowed.get()) { "The loaded macro session has ended." }
                val overlayContext = checkNotNull(accessibilityConnection.getLocalService()).getOverlayContext()
                session.overlayContext = overlayContext
                overlays.navigateTo(overlayContext, AdvancedOverlayProofMenu(
                    state = state,
                    onPlay = ::play,
                    onStopRun = ::stopRun,
                    onSettingsUpdated = ::updateChosenValues,
                    onEditMacro = ::editMacro,
                    onSwitchMacro = ::openScenarioSwitcher,
                    onOpenHome = ::openHome,
                    onClose = ::close,
                    onAttached = { attached ->
                        if (active === session && !session.closing) {
                            if (attached) {
                                mutableState.value = mutableState.value.copy(phase = OverlayMacroProofPhase.LOADED)
                                event("Capture and overlay are loaded. Play uses the latest saved revision.")
                            } else finish(session, "The live overlay window could not attach.")
                        }
                    },
                    onDisposed = {
                        if (active === session && !session.closing) finish(session, "The live overlay was closed.")
                    },
                ))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!session.closing) finish(session, "Unable to prepare the loaded overlay: ${error.message}")
            }
        }
        session.observation?.start()
        session.accessibilityObservation?.start()
        if (session.allowed.get()) session.preparation?.start()
        return true
    }

    @MainThread
    fun play() {
        Log.d(TAG, "Play requested: phase=${state.value.phase}, run=${state.value.run.status}")
        val session = active ?: return
        if (!state.value.canPlay || session.closing || homeSelectionMutex.isLocked) return
        session.coordinator.play()
    }

    @MainThread
    fun stopRun() {
        Log.d(TAG, "Stop requested: phase=${state.value.phase}, run=${state.value.run.status}")
        active?.takeIf { !it.closing }?.coordinator?.stop()
    }

    private fun openHome() {
        if (active?.closing != false) return
        startActivity(Intent().apply {
            component = appComponentsProvider.scenarioActivityComponentName
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        })
    }

    private fun showMenu() {
        if (active?.closing != false) return
        overlays.revealLoadedMacro()
    }

    private fun hideMenu() {
        if (active?.closing != false) return
        overlays.hideAll()
    }

    private fun onNotificationDismissed() {
        if (active?.closing != false) return
        when (determineNotificationDismissAction(overlays.isOverlayStackHidden(),
            state.value.isRunning, overlays.hasOverlayAboveRoot())) {
            NotificationDismissAction.DO_NOTHING -> Unit
            NotificationDismissAction.RESTORE_OVERLAY -> showMenu()
            NotificationDismissAction.STOP_SCENARIO -> close()
        }
    }

    private fun openScenarioSwitcherAfterStop() {
        val session = active?.takeIf { !it.closing && it.generalOverlay } ?: return
        if (session.notificationSwitch?.isActive == true) return
        session.notificationSwitch = scope.launch {
            stopRun()
            val stopped = withTimeoutOrNull(5_000) { state.first { !it.isRunning } }
            if (stopped != null && active === session && !session.closing) {
                showMenu()
                openScenarioSwitcher()
            }
        }
    }

    private fun openScenarioSwitcher() {
        val session = active ?: return
        if (!session.generalOverlay || !state.value.canEditMacro || session.closing) return
        if (overlays.getBackStackTop() is ScreenScenarioSwitchDialog) return
        overlays.navigateTo(checkNotNull(session.overlayContext), ScreenScenarioSwitchDialog("advanced:${session.macroId}") { choice ->
            if (choice is ScreenScenarioChoice.Smart)
                return@ScreenScenarioSwitchDialog switchToSmart(choice.scenario)
            switchToAdvanced((choice as ScreenScenarioChoice.Advanced).macro.id)
        }, hideCurrent = true)
    }

    private suspend fun switchToAdvanced(id: String): Boolean {
        val session = active ?: return false
        if (active !== session || session.closing || !state.value.canEditMacro) return false
        if (!ScreenProofReservation.beginMacroSwitch(session.owner, id)) return false
        mutableState.value = state.value.copy(switchingMacro = true)
        return try {
            session.coordinator.reset()
            val document = withContext(Dispatchers.IO) { session.store.snapshot(id) }
            if (active !== session || session.closing) return false
            if (!ScreenProofReservation.completeMacroSwitch(session.owner, id)) return false
            session.macroId = id
            session.lastDocument = document
            mutableState.value = state.value.copy(macroId = id, run = PythonWorkerProofState(), settingsError = null)
            updateDocument(document)
            event("Switched scenario; capture stays loaded and Play starts the selected macro.")
            true
        } finally {
            ScreenProofReservation.cancelMacroSwitch(session.owner)
            if (active === session) mutableState.value = state.value.copy(switchingMacro = false)
        }
    }

    /** Home and the floating switcher share the same capture-transfer and macro-switch paths. */
    suspend fun selectFromHome(selection: HomeMacroSelection): Boolean = homeSelectionMutex.withLock {
        val session = active?.takeIf { it.generalOverlay && !it.closing } ?: return@withLock false
        if (selection is HomeMacroSelection.Advanced && selection.id == session.macroId) {
            showMenu()
            return@withLock true
        }
        if (state.value.editorOpen || state.value.imageCaptureBusy || state.value.settingsSaving ||
            state.value.switchingMacro || overlays.hasOverlayAboveRoot()) return@withLock false
        stopRun()
        if (withTimeoutOrNull(5_000) { state.first { !it.isRunning } } == null || active !== session)
            return@withLock false
        when (selection) {
            is HomeMacroSelection.Advanced -> switchToAdvanced(selection.id).also { if (it) showMenu() }
            is HomeMacroSelection.Smart -> switchToSmart(selection.scenario)
            is HomeMacroSelection.Simple -> withContext(NonCancellable) {
                finish(session, null)
                session.cleanup?.join()
                active == null && accessibilityConnection.getLocalService()?.launchDumbScenario(selection.scenario) == true
            }
        }
    }

    /** Editing owns a stopped session turn; capture stays loaded for the next saved Play. */
    @MainThread
    fun editMacro() {
        val session = active?.takeIf { !it.closing } ?: return
        if (!state.value.canEditMacro || session.editor != null) return
        // Exclude Play/capture before loading the document or queuing the overlay window.
        mutableState.value = mutableState.value.copy(editorOpen = true)
        try {
            val editor = AdvancedMacroEditorSession(
                session.store, session.macroId, PythonSourceAnalyzer(applicationContext), scope,
                onSaved = { document ->
                    if (active === session && !session.closing) {
                        session.lastDocument = document
                        updateDocument(document)
                        event("Saved authored revision ${document.revision}; the next Play uses it.")
                    }
                },
            )
            session.editor = editor
            overlays.navigateTo(checkNotNull(session.overlayContext), AdvancedOverlayEditorDialog(
                editor, onRequestDismiss = { returnFromEditor(session, editor) },
                onCapture = { returnFromEditor(session, editor) { captureImageTarget() } },
                onScreenTool = { tool -> openEditorTool(session, tool) },
            ), hideCurrent = true)
            event("Macro editor opened over the underlying app; Play waits until it returns.")
        } catch (error: Exception) {
            finish(session, "Unable to open the macro editor: ${error.message}")
        }
    }

    private fun openEditorTool(session: LoadedSession, tool: AdvancedScreenTool) {
        if (active !== session || session.closing || session.editor == null) return
        val context = checkNotNull(session.overlayContext)
        when (tool) {
            is AdvancedScreenTool.ExternalAction -> overlays.navigateTo(context,
                io.github.vibhor1102.macrion.feature.smart.config.ui.action.external.ExternalActionSelectionDialog(tool.onConfirm))
            is AdvancedScreenTool.Position -> overlays.navigateTo(context,
                PositionSelectorMenu(itemBriefDescription = tool.description, onConfirm = tool.onConfirm,
                    useRecordedSwipeDuration = true), hideCurrent = true)
            is AdvancedScreenTool.Branch -> overlays.navigateTo(context,
                AdvancedBranchScreenMenu(tool, { openEditorTool(session, it) }) { description ->
                    val request = org.json.JSONObject().put("strokes", org.json.JSONArray(
                        io.github.vibhor1102.macrion.advanced.source.recordedGestureJson(description)))
                    val strokes = request.getJSONArray("strokes")
                    for (index in 0 until strokes.length()) {
                        val stroke = strokes.getJSONObject(index)
                        stroke.put("durationMs", (stroke.remove("duration") as Number).toDouble().times(1000).toLong())
                        stroke.put("startMs", (stroke.remove("start") as Number).toDouble().times(1000).toLong())
                    }
                    val gesture = io.github.vibhor1102.macrion.advanced.proof.resolveAdvancedRecordedGesture(
                        request, Rect(0, 0, session.dimensions.x, session.dimensions.y))
                    session.editorPreviewJob = kotlinx.coroutines.currentCoroutineContext()[Job]
                    try {
                        check(active === session && session.allowed.get() && session.editor != null)
                        delay(CAPTURE_REDRAW_DELAY_MS)
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        check(session.allowed.get())
                        // An accepted physical gesture must finish before closing releases capture.
                        check(withContext(NonCancellable) { actions.dispatchGestureResult(gesture) }) {
                            "Android did not complete the test gesture."
                        }
                    } finally { session.editorPreviewJob = null }
                }, hideCurrent = true)
            is AdvancedScreenTool.Capture -> {
                lateinit var menu: AdvancedOverlayImageCaptureMenu
                var cancelled = false
                menu = AdvancedOverlayImageCaptureMenu(
                    onRequestScreenshot = {
                        if (session.editorToolJob?.isActive != true) session.editorToolJob = scope.launch {
                            var copy: Bitmap? = null
                            try {
                                withContext(nativeDispatcher) { recorder.acquireFreshBitmap(); Unit }
                                if (!menu.hideForCapture()) return@launch
                                delay(CAPTURE_REDRAW_DELAY_MS)
                                val deadline = SystemClock.elapsedRealtime() + CAPTURE_START_TIMEOUT_MS
                                while (!cancelled && session.allowed.get() && copy == null && SystemClock.elapsedRealtime() < deadline) {
                                    withContext(nativeDispatcher) {
                                        recorder.acquireFreshBitmap()?.let { frame ->
                                            check(frame.width == session.dimensions.x && frame.height == session.dimensions.y)
                                            copy = checkNotNull(frame.copy(Bitmap.Config.ARGB_8888, false))
                                        }
                                    }
                                    if (copy == null) delay(20)
                                }
                                if (!cancelled && session.allowed.get()) {
                                    if (menu.showCapture(checkNotNull(copy) { "No fresh screen frame arrived." })) copy = null
                                }
                            } catch (error: Exception) {
                                if (error is CancellationException) throw error
                                if (!cancelled && session.allowed.get()) menu.showError(error.message ?: "Capture failed")
                            } finally { copy?.recycle() }
                        }
                    },
                    onSave = { area, bitmap ->
                        if (!cancelled && session.allowed.get()) {
                            menu.complete { tool.onConfirm(area, bitmap, session.dimensions.x, session.dimensions.y) }
                        } else bitmap.recycle()
                    },
                    onCancelled = { cancelled = true; session.editorToolJob?.cancel() },
                    onClose = { overlays.navigateUp(context) }, colorCapture = tool.color, returnToParent = true,
                )
                overlays.navigateTo(context, menu, hideCurrent = true)
            }
        }
    }

    private fun returnFromEditor(
        session: LoadedSession,
        editor: AdvancedMacroEditorSession,
        afterClose: () -> Unit = {},
    ) {
        if (active !== session || session.closing || session.editor !== editor || session.editorReturn != null) return
        session.editorReturn = scope.launch(start = CoroutineStart.LAZY) {
            try {
                editor.closeAndDrain()
                if (active !== session || session.closing || session.editor !== editor) return@launch
                // The callback runs after the editor window is destroyed, so the next Play
                // cannot accidentally observe its opaque form instead of the underlying app.
                overlays.navigateUpToRoot(checkNotNull(session.overlayContext)) {
                    if (active === session && !session.closing && session.editor === editor) {
                        session.editor = null
                        session.editorReturn = null
                        mutableState.value = mutableState.value.copy(editorOpen = false)
                        event("Editor closed; capture remains loaded and Play uses the latest saved revision.")
                        afterClose()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                session.editorReturn = null
                finish(session, "Unable to return from the macro editor: ${error.message}")
            }
        }
        session.editorReturn?.start()
    }

    @MainThread
    fun setTargetVisible(visible: Boolean) {
        if (active?.generalOverlay == true) return
        mutableState.value = mutableState.value.copy(targetVisible = visible)
        active?.let { session ->
            session.targetVisible.set(visible)
            if (!visible && !session.closing) {
                session.coordinator.stop()
                event("The controlled target is hidden; the run stops while its overlay remains loaded.")
            }
        }
    }

    /** A newly resumed controlled target may move; an old run must never tap its former bounds. */
    @MainThread
    fun setTargetArea(area: Rect) {
        val session = active ?: return
        if (session.generalOverlay) return
        if (session.area == area) return
        if (!session.closing) session.coordinator.stop()
        session.area = Rect(area)
        val valid = !area.isEmpty && Rect(0, 0, session.dimensions.x, session.dimensions.y).contains(area)
        mutableState.value = mutableState.value.copy(targetAreaValid = valid)
        if (!session.closing) event("The controlled target moved; only a fresh Play may use its new bounds.")
    }

    @MainThread
    fun updateChosenValues(values: Map<String, AdvancedSettingValue>) {
        val session = active?.takeIf { !it.closing } ?: return
        if (!state.value.isLoaded || state.value.settingsSaving || state.value.imageCaptureBusy || state.value.editorOpen || values.isEmpty() ||
            session.coordinator.state.value.worker.status == PythonWorkerProofStatus.STARTING) return
        val detached = values.toMap()
        val declarations = state.value.settings.toList()
        mutableState.value = mutableState.value.copy(settingsSaving = true, settingsError = null)
        session.settingsUpdate = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withContext(Dispatchers.IO) { session.store.updateChosenValues(session.macroId, detached, declarations) }
                if (active === session && !session.closing) {
                    mutableState.value = mutableState.value.copy(chosenValues = mutableState.value.chosenValues + detached)
                    event("Saved setting values; subsequent Python reads use the new values.")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (active === session && !session.closing) {
                    mutableState.value = mutableState.value.copy(settingsError = "Unable to save macro settings: ${error.message}")
                    event("Unable to save macro settings: ${error.message}")
                }
            } finally {
                if (active === session && !session.closing) {
                    mutableState.value = mutableState.value.copy(settingsSaving = false)
                }
            }
        }
        session.settingsUpdate?.start()
    }

    /** Capture edits the saved macro while stopped; the next Play receives the new revision. */
    @MainThread
    fun captureImageTarget() = captureScreenTarget(colorCapture = false)

    @MainThread
    fun captureColorTarget() = captureScreenTarget(colorCapture = true)

    private fun captureScreenTarget(colorCapture: Boolean) {
        val session = active?.takeIf { !it.closing } ?: return
        if (!state.value.canCaptureTarget || session.capture != null) return
        val operation = ScreenTargetCapture(colorCapture)
        session.capture = operation
        // Publish the gate before opening any dialog, so rapid Play/capture requests cannot race.
        mutableState.value = mutableState.value.copy(imageCaptureBusy = true)
        try {
            overlays.navigateTo(checkNotNull(session.overlayContext), AdvancedOverlayImageCaptureDialog(
                targetNames = if (colorCapture) state.value.colorTargetNames else state.value.imageTargetNames,
                onContinue = { id, name -> openCaptureSelector(session, operation, id, name) },
                onCancelled = { cancelTargetCapture(session, operation) },
                onClose = ::close,
                conflictingTargetIds = (if (colorCapture) state.value.imageTargetNames else state.value.colorTargetNames).keys +
                    state.value.textTargetNames.keys + state.value.numberTargetNames.keys,
                colorCapture = colorCapture,
            ), hideCurrent = true)
            event("${operation.label} capture opened; Play is blocked until capture is saved or cancelled.")
        } catch (error: Exception) {
            cancelTargetCapture(session, operation)
            event("Unable to open ${operation.label.lowercase()} capture: ${error.message}")
        }
    }

    private fun openCaptureSelector(session: LoadedSession, operation: ScreenTargetCapture, id: String, name: String) {
        if (!captureAllowed(session, operation)) return
        val menu = AdvancedOverlayImageCaptureMenu(
            onRequestScreenshot = { requestCaptureFrame(session, operation) },
            onSave = { area, bitmap -> saveCapturedTarget(session, operation, id, name, area, bitmap) },
            onCancelled = { cancelTargetCapture(session, operation) },
            onClose = ::close,
            colorCapture = operation.colorCapture,
        )
        operation.menu = menu
        try {
            overlays.navigateTo(checkNotNull(session.overlayContext), menu, hideCurrent = true)
        } catch (error: Exception) {
            cancelTargetCapture(session, operation)
            event("Unable to open the capture selector: ${error.message}")
            overlays.navigateUpToRoot(checkNotNull(session.overlayContext))
        }
    }

    private fun captureAllowed(session: LoadedSession, operation: ScreenTargetCapture): Boolean =
        active === session && !session.closing && session.allowed.get() &&
            session.capture === operation && !operation.cancelled

    private fun requestCaptureFrame(session: LoadedSession, operation: ScreenTargetCapture) {
        if (!captureAllowed(session, operation) || operation.request?.isActive == true || operation.save?.isActive == true) return
        operation.request = scope.launch(start = CoroutineStart.LAZY) {
            var detached: Bitmap? = null
            try {
                session.coordinator.stopAndDrain()
                check(captureAllowed(session, operation) && session.targetVisible.get()) {
                    "The capture session is no longer available."
                }
                // Drain before hiding. The hide itself dirties a static display, so its new
                // frame cannot accidentally be consumed as the discarded baseline frame.
                // This is a pooled bitmap; it must not be retained or recycled here.
                withContext(nativeDispatcher) { recorder.acquireFreshBitmap(); Unit }
                if (!captureAllowed(session, operation) || operation.menu?.hideForCapture() != true) return@launch
                // Allow the compositor to supply the dirty frame without our windows.
                // Root/identity windows remain attached but hidden throughout.
                delay(CAPTURE_REDRAW_DELAY_MS)
                check(captureAllowed(session, operation) && session.targetVisible.get()) {
                    "The capture session is no longer available."
                }
                val deadline = SystemClock.elapsedRealtime() + CAPTURE_START_TIMEOUT_MS
                while (captureAllowed(session, operation) && detached == null && SystemClock.elapsedRealtime() < deadline) {
                    withContext(nativeDispatcher) {
                        recorder.acquireFreshBitmap()?.let { pooled ->
                            check(pooled.width == session.dimensions.x && pooled.height == session.dimensions.y) {
                                "Captured display geometry changed; load the macro again."
                            }
                            // Assign inside the dispatcher block: cancellation while returning
                            // to Main still leaves this owned copy available to the finally block.
                            detached = checkNotNull(pooled.copy(Bitmap.Config.ARGB_8888, false))
                        }
                    }
                    if (detached == null) delay(20L)
                }
                check(captureAllowed(session, operation)) { "The target capture has ended." }
                val bitmap = checkNotNull(detached) { "No screen capture arrived within two seconds." }
                if (operation.menu?.showCapture(bitmap) == true) detached = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (captureAllowed(session, operation)) {
                    val message = "Unable to capture a ${operation.label.lowercase()} target: ${error.message}"
                    operation.menu?.showError(message)
                    event(message)
                }
            } finally {
                detached?.recycle()
            }
        }
        operation.request?.start()
    }

    /** The menu transfers an independent crop here. Confirm commits a save, even if Close follows. */
    private fun saveCapturedTarget(
        session: LoadedSession, operation: ScreenTargetCapture, id: String, name: String, area: Rect, bitmap: Bitmap,
    ) {
        if (!captureAllowed(session, operation) || operation.save?.isActive == true) {
            bitmap.recycle()
            return
        }
        val ownedArea = Rect(area)
        operation.save = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val document = withContext(NonCancellable + Dispatchers.IO) {
                    require(!ownedArea.isEmpty && Rect(0, 0, session.dimensions.x, session.dimensions.y).contains(ownedArea)) {
                        "The selected target is outside the captured frame."
                    }
                    require(bitmap.width == ownedArea.width() && bitmap.height == ownedArea.height()) {
                        "The selected target dimensions do not match its capture area."
                    }
                    require(bitmap.width.toLong() * bitmap.height <= MAX_CAPTURE_IMAGE_PIXELS) { "The selected target is too large." }
                    // Read the latest source at commit time, then optimistically publish. A
                    // simultaneous editor save must be reported rather than overwritten.
                    val current = session.store.load(session.macroId)
                    val selectedArea = AdvancedScreenRect(ownedArea.left, ownedArea.top, ownedArea.right, ownedArea.bottom)
                    val draft = if (operation.colorCapture) {
                        current.draft.withCapturedColorTarget(
                            id, name, bitmap, session.dimensions.x, session.dimensions.y, selectedArea,
                        )
                    } else {
                        current.draft.requireCapturedTargetKeyAvailable(id, colorCapture = false)
                        val bytes = ByteArrayOutputStream().use { output ->
                            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "Unable to encode the selected image." }
                            output.toByteArray()
                        }
                        current.draft.withReferenceDisplay(session.dimensions.x, session.dimensions.y).copy(imageTargets = putAdvancedCapturedImageTarget(
                            current.draft.imageTargets, id, name, bytes,
                            AdvancedImageGeometry(session.dimensions.x, session.dimensions.y, selectedArea),
                        ))
                    }
                    session.store.save(current.id, draft, current.revision)
                }
                if (captureAllowed(session, operation)) {
                    session.lastDocument = document
                    updateDocument(document)
                    event("Saved ${operation.label.lowercase()} target '$id' at revision ${document.revision}; the next Play uses it.")
                    operation.menu?.complete {
                        // Re-enable Play only after the screenshot selector and identity
                        // dialog have actually been destroyed and the root overlay returned.
                        if (captureAllowed(session, operation)) {
                            session.capture = null
                            mutableState.value = mutableState.value.copy(imageCaptureBusy = false)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (captureAllowed(session, operation)) {
                    val message = "Unable to save the captured ${operation.label.lowercase()} target: ${error.message}"
                    operation.menu?.showError(message)
                    event(message)
                }
            } finally {
                bitmap.recycle()
            }
        }
        operation.save?.start()
    }

    private fun cancelTargetCapture(session: LoadedSession, operation: ScreenTargetCapture) {
        if (session.capture !== operation || operation.cancelled) return
        operation.cancelled = true
        operation.request?.cancel()
        scope.launch {
            operation.request?.join()
            operation.save?.join()
            if (active === session && !session.closing && session.capture === operation) {
                session.capture = null
                mutableState.value = mutableState.value.copy(imageCaptureBusy = false)
                event("${operation.label} capture closed; any confirmed save has finished.")
            }
        }
    }

    @MainThread
    fun close() {
        Log.d(TAG, "Close requested: phase=${state.value.phase}, run=${state.value.run.status}")
        active?.let { session ->
            if (!session.closing) finish(session, null)
            else if (session.cleanup?.isActive != true) beginCleanup(session)
        }
    }

    private fun createRun(
        session: LoadedSession,
        document: AdvancedMacroDocument,
        runAllowed: () -> Boolean,
    ): OverlayMacroProofRun {
        val declarations = document.draft.settings.associateBy { it.key }
        val capabilities = ScreenProofCapabilities(
            recorder, actions, nativeDispatcher, session.ready, session.done, session.area, session.dimensions,
            ownedImageTargets = document.draft.imageTargets,
            ownedColorTargets = document.draft.colorTargets,
            ownedTextTargets = document.draft.textTargets,
            ownedNumberTargets = document.draft.numberTargets,
            ownedGestures = document.draft.gestures,
            referenceLayout = document.draft.effectiveReferenceLayout(),
            displayInfoProvider = { withContext(Dispatchers.Main.immediate) { displayConfig.readDisplayInfo() } },
            ocrModelsProvider = { required -> prepareScreenProofOcrModels(ocrModelsRepository, required) },
            settingReader = { key ->
                session.store.readSetting(document.id, declarations[key] ?: error("Unknown macro setting: $key"))
            },
            allowDisplayGestures = session.generalOverlay,
        ) {
            check(session.allowed.get() && runAllowed() && ScreenProofReservation.isOwnedBy(session.owner)) {
                "This macro run no longer accepts host commands."
            }
            check(session.generalOverlay || session.targetVisible.get()) { "The controlled diagnostic target is no longer visible." }
            check(accessibilityConnection.isServiceStarted()) { "Macrion's accessibility service is unavailable." }
            check(displayConfig.displayConfig.sizePx == session.dimensions) { "The captured display geometry changed." }
        }
        val controller = PythonWorkerProofController(this, capabilityExecutor = capabilities)
        return object : OverlayMacroProofRun {
            private var project: io.github.vibhor1102.macrion.advanced.project.PythonRunProject? = null
            private var runFiles: io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroRunFiles? = null
            override val state: StateFlow<PythonWorkerProofState> = controller.state
            override suspend fun start() {
                withContext(Dispatchers.IO) { runFiles = session.store.prepareRunFiles(document.id, document.revision) }
                check(runAllowed()) { "The macro run stopped during file preparation." }
                capabilities.initialize()
                check(runAllowed()) { "The macro run stopped during preparation." }
                try {
                    withContext(Dispatchers.IO) { session.store.recordStart(document.id, System.currentTimeMillis()) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    event("Unable to save usage statistics: ${failure.message}")
                }
                check(runAllowed()) { "The macro run stopped during preparation." }
                // Assignment stays inside the I/O block: cancellation while dispatching
                // back to Main must not lose ownership of an already created directory.
                withContext(Dispatchers.IO) {
                    project = io.github.vibhor1102.macrion.advanced.project.PythonRunProject.create(filesDir,
                        document.draft.pythonFiles())
                }
                check(runAllowed()) { "The macro run stopped during source preparation." }
                controller.runProject(checkNotNull(project).directory, document.screenProofWorkerMetadataJson(runFiles))
            }
            override fun stop() = controller.stop()
            override suspend fun stopAndDrain() {
                controller.stopAndDrainCapabilities()
                check(withTimeoutOrNull(WORKER_STOP_TIMEOUT_MS) { controller.state.first { !it.isActive } } != null) {
                    "The Python worker has not confirmed shutdown."
                }
            }
            override suspend fun close(outcome: PythonWorkerProofStatus) {
                controller.close()
                capabilities.close()
                val logFailure = withContext(Dispatchers.IO) {
                    val failure = try { runFiles?.finish(outcome.name.lowercase(java.util.Locale.ROOT)); null }
                        catch (error: Exception) { "Unable to save the run outcome: ${error.message}" }
                    project?.close()
                    project = null
                    failure
                }
                logFailure?.let(::event)
            }
        }
    }

    private suspend fun awaitFirstFrame(session: LoadedSession) {
        val deadline = SystemClock.elapsedRealtime() + CAPTURE_START_TIMEOUT_MS
        while (session.allowed.get() && SystemClock.elapsedRealtime() < deadline) {
            val frame = withContext(nativeDispatcher) { recorder.acquireLatestBitmap() }
            if (frame != null) {
                check(frame.width == session.dimensions.x && frame.height == session.dimensions.y) {
                    "Captured geometry does not match the display."
                }
                return
            }
            delay(20L)
        }
        error("Screen capture did not provide a frame within two seconds.")
    }

    private suspend fun switchToSmart(scenario: Scenario): Boolean {
        val session = active ?: return false
        if (!state.value.canEditMacro || session.closing) return false
        return withContext(NonCancellable) {
            session.preserveCapture = true
            finish(session, null)
            session.cleanup?.join()
            if (active != null) {
                session.preserveCapture = false
                close()
                return@withContext false
            }
            var smartAccepted = false
            try {
                // Release and admit Smart synchronously, after the old windows/worker have drained.
                ScreenProofReservation.release(session.owner)
                smartAccepted = accessibilityConnection.getLocalService()?.launchSmartScenarioWithCurrentCapture(scenario) == true
                smartAccepted
            } finally {
                if (!smartAccepted) {
                    recorder.stopProjection()
                    displayConfig.stopMonitoring()
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                notifications.destroyNotification()
                stopSelf()
            }
        }
    }

    private fun finish(session: LoadedSession, error: String?) {
        if (active !== session || session.closing) return
        // Loaded ownership and run ownership are both revoked before any remote/physical cleanup.
        session.allowed.set(false)
        session.closing = true
        session.error = error
        mutableState.value = mutableState.value.copy(phase = OverlayMacroProofPhase.CLOSING)
        event(error ?: "Closing the loaded macro; rejecting further host work.")
        session.coordinator.stop()
        beginCleanup(session)
    }

    private fun beginCleanup(session: LoadedSession) {
        session.cleanup = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withContext(NonCancellable) {
                    // A committed user save belongs to this loaded session. Blocking disk I/O
                    // cannot be abandoned by cancelling its coroutine during Close.
                    session.settingsUpdate?.join()
                    session.editorReturn?.join()
                    session.editorPreviewJob?.cancelAndJoin()
                    session.editorToolJob?.cancelAndJoin()
                    session.editor?.closeAndDrain()
                    session.capture?.let { capture ->
                        capture.cancelled = true
                        capture.request?.cancelAndJoin()
                        capture.save?.join()
                    }
                    session.preparation?.cancelAndJoin()
                    session.coordinator.close()
                    session.observation?.cancelAndJoin()
                    session.accessibilityObservation?.cancelAndJoin()
                    if (!overlays.isEmpty()) {
                        overlays.closeAll(checkNotNull(session.overlayContext) {
                            "The loaded overlay's accessibility context is unavailable."
                        })
                    }
                    overlays.awaitEmptyForProof(OVERLAY_STOP_TIMEOUT_MS)
                    if (!session.preserveCapture) withContext(nativeDispatcher) { recorder.stopProjection() }
                    displayConfig.removeOrientationListener(session.orientationListener)
                    if (!session.preserveCapture) displayConfig.stopMonitoring()
                    session.ready?.recycle()
                    session.done?.recycle()
                    session.notificationSwitch?.cancel()
                    session.notificationObservation?.cancelAndJoin()
                    if (!session.preserveCapture) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        notifications.destroyNotification()
                    }
                    if (!session.preserveCapture) ScreenProofReservation.release(session.owner)
                    if (active === session) {
                        active = null
                        mutableState.value = mutableState.value.copy(
                            phase = if (session.error == null) OverlayMacroProofPhase.EMPTY else OverlayMacroProofPhase.ERROR,
                            run = session.coordinator.state.value.worker,
                            settingsSaving = false,
                            imageCaptureBusy = false,
                            editorOpen = false,
                            generalOverlay = false,
                            sessionToken = null,
                        )
                        event("Worker, capture and overlay released; another scenario can load.")
                    }
                    if (!session.preserveCapture) stopSelf()
                }
            } catch (error: Exception) {
                // Do not transfer capture ownership until host work and actual overlay destruction are proven.
                event("Loaded-session cleanup failed: ${error.message}. Close can retry.")
            } finally {
                if (destroyed && active == null) dispose()
            }
        }
        session.cleanup?.start()
    }

    private fun updateDocument(document: AdvancedMacroDocument) {
        mutableState.value = mutableState.value.copy(
            macroName = document.draft.name, macroId = document.id, revision = document.revision,
            settings = document.draft.settings, chosenValues = document.settingValues(), showInputs = document.draft.showInputs,
            imageTargetNames = document.draft.imageTargets.associate { it.id to it.name },
            colorTargetNames = document.draft.colorTargets.associate { it.id to it.name },
            textTargetNames = document.draft.textTargets.associate { it.id to it.name },
            numberTargetNames = document.draft.numberTargets.associate { it.id to it.name },
        )
    }

    private fun reportLoadFailure(message: String) {
        mutableState.value = mutableState.value.copy(
            phase = OverlayMacroProofPhase.ERROR, generalOverlay = false, sessionToken = null,
            events = listOf(message),
        )
    }

    private fun event(message: String) {
        Log.d(TAG, message)
        mutableState.value = mutableState.value.copy(events = (mutableState.value.events + message).takeLast(MAX_EVENTS))
    }

    override fun onDestroy() {
        destroyed = true
        close()
        if (active == null) dispose()
        super.onDestroy()
    }

    private fun dispose() {
        nativeDispatcher.close()
        scope.cancel()
    }

    private inner class LoadedSession(
        val owner: Any,
        val dimensions: Point,
        var area: Rect,
        var macroId: String,
        val store: AdvancedMacroStore,
        val generalOverlay: Boolean,
    ) {
        val token: String = UUID.randomUUID().toString()
        val allowed = AtomicBoolean(true)
        val targetVisible = AtomicBoolean(true)
        var ready: Bitmap? = null
        var done: Bitmap? = null
        lateinit var coordinator: OverlayMacroProofRunCoordinator
        var lastDocument: AdvancedMacroDocument? = null
        var overlayContext: android.content.Context? = null
        var preparation: Job? = null
        var observation: Job? = null
        var accessibilityObservation: Job? = null
        var notificationObservation: Job? = null
        var notificationSwitch: Job? = null
        var preserveCapture = false
        var cleanup: Job? = null
        var settingsUpdate: Job? = null
        var editor: AdvancedMacroEditorSession? = null
        var editorReturn: Job? = null
        var editorToolJob: Job? = null
        var editorPreviewJob: Job? = null
        var capture: ScreenTargetCapture? = null
        var closing = false
        var error: String? = null
        val orientationListener: (android.content.Context) -> Unit = {
            if (active === this && !closing) finish(this, "Display orientation changed; load the macro again.")
        }
    }

    private class ScreenTargetCapture(val colorCapture: Boolean) {
        val label: String get() = if (colorCapture) "Color" else "Image"
        var menu: AdvancedOverlayImageCaptureMenu? = null
        var request: Job? = null
        var save: Job? = null
        var cancelled = false
    }

    private companion object {
        const val TAG = "AdvancedOverlayProof"
        const val CAPTURE_START_TIMEOUT_MS = 2_000L
        const val CAPTURE_REDRAW_DELAY_MS = 250L
        const val MAX_CAPTURE_IMAGE_PIXELS = 4_000_000L
        const val WORKER_STOP_TIMEOUT_MS = 5_000L
        const val OVERLAY_STOP_TIMEOUT_MS = 5_000L
        const val MAX_EVENTS = 60
    }
}
