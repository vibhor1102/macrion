/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.app.NotificationChannel
import android.app.NotificationManager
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
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofController
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofState
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofStatus
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofCapabilities
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofReservation
import io.github.vibhor1102.macrion.advanced.proof.screenProofWorkerMetadataJson
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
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
import javax.inject.Inject

/** Internal proof: capture/overlay stay loaded while every Play owns a fresh, disposable worker. */
@AndroidEntryPoint
internal class OverlayMacroProofHostService : Service() {
    @Inject lateinit var recorder: DisplayRecorder
    @Inject lateinit var actions: AndroidActionExecutor
    @Inject lateinit var displayConfig: DisplayConfigManager
    @Inject lateinit var accessibilityConnection: LocalAccessibilityServiceConnection
    @Inject lateinit var overlays: OverlayManager

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val nativeDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Macrion-overlay-proof").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val mutableState = MutableStateFlow(OverlayMacroProofState())
    val state: StateFlow<OverlayMacroProofState> = mutableState.asStateFlow()
    private val localBinder = LocalBinder()
    private var active: LoadedSession? = null
    private var destroyed = false

    inner class LocalBinder : Binder() {
        val service: OverlayMacroProofHostService get() = this@OverlayMacroProofHostService
    }

    override fun onBind(intent: Intent): IBinder = localBinder

    // A launched foreground session owns its lifetime. Unbinding a launcher must not close it.
    override fun onUnbind(intent: Intent?): Boolean = super.onUnbind(intent)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (active == null) stopSelf(startId)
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
    ) {
        if (destroyed || active != null) return
        if (!ScreenProofReservation.isOwnedBy(reservationOwner)) {
            reportLoadFailure("The diagnostic display was not reserved; load the macro again.")
            return
        }
        val unavailable = ScreenProofReservation.unavailableReason(this, ignoreReservation = true)
        if (unavailable != null) {
            ScreenProofReservation.release(reservationOwner)
            reportLoadFailure(unavailable)
            return
        }

        val session: LoadedSession
        try {
            require(!targetArea.isEmpty && Rect(0, 0, displaySize.x, displaySize.y).contains(targetArea)) {
                "The controlled target is outside the display."
            }
            session = LoadedSession(reservationOwner, Point(displaySize), Rect(targetArea), macroId, store)
            session.ready = checkNotNull(readyBitmap.copy(Bitmap.Config.ARGB_8888, false))
            try {
                session.done = checkNotNull(doneBitmap.copy(Bitmap.Config.ARGB_8888, false))
            } catch (error: Exception) {
                session.ready.recycle()
                throw error
            }
            session.coordinator = OverlayMacroProofRunCoordinator(
                scope,
                snapshot = { withContext(Dispatchers.IO) { store.snapshot(macroId) } },
                factory = { document, runAllowed -> createRun(session, document, runAllowed) },
            )
        } catch (error: Exception) {
            ScreenProofReservation.release(reservationOwner)
            reportLoadFailure("Unable to prepare the loaded macro: ${error.message}")
            return
        }
        active = session
        session.targetVisible.set(mutableState.value.targetVisible)
        mutableState.value = mutableState.value.copy(
            phase = OverlayMacroProofPhase.LOADING,
            macroId = macroId,
            run = PythonWorkerProofState(),
            settingsSaving = false, settingsError = null,
            targetAreaValid = true,
            events = listOf("Loading capture and the saved macro's live overlay."),
        )

        try {
            ContextCompat.startForegroundService(this, Intent(this, OverlayMacroProofHostService::class.java))
            startForegroundMediaProjectionServiceCompat(NOTIFICATION_ID, createNotification())
            displayConfig.startMonitoring(this)
            displayConfig.addOrientationListener(session.orientationListener)
            check(displayConfig.displayConfig.sizePx == session.dimensions) { "Display geometry changed before capture started." }
        } catch (error: Exception) {
            finish(session, "Unable to load capture: ${error.message}")
            return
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
                recorder.startProjection(resultCode, data) {
                    scope.launch {
                        if (active === session && !session.closing) finish(session, "Screen capture permission ended.")
                    }
                }
                withContext(nativeDispatcher) { recorder.startScreenRecord(session.dimensions) }
                awaitFirstFrame(session)
                check(session.allowed.get()) { "The loaded macro session has ended." }
                val overlayContext = checkNotNull(accessibilityConnection.getLocalService()).getOverlayContext()
                session.overlayContext = overlayContext
                overlays.navigateTo(overlayContext, AdvancedOverlayProofMenu(
                    state = state,
                    onPlay = ::play,
                    onStopRun = ::stopRun,
                    onSettingsUpdated = ::updateChosenValues,
                    onClose = ::close,
                    onAttached = { attached ->
                        if (!attached && active === session && !session.closing) {
                            finish(session, "The live overlay window could not attach.")
                        }
                    },
                    onDisposed = {
                        if (active === session && !session.closing) finish(session, "The live overlay was closed.")
                    },
                ))
                mutableState.value = mutableState.value.copy(phase = OverlayMacroProofPhase.LOADED)
                event("Capture and overlay are loaded. Play uses the latest saved revision.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!session.closing) finish(session, "Unable to prepare the loaded overlay: ${error.message}")
            }
        }
        session.observation?.start()
        session.accessibilityObservation?.start()
        if (session.allowed.get()) session.preparation?.start()
    }

    @MainThread
    fun play() {
        Log.d(TAG, "Play requested: phase=${state.value.phase}, run=${state.value.run.status}")
        val session = active ?: return
        if (!state.value.canPlay || session.closing) return
        session.coordinator.play()
    }

    @MainThread
    fun stopRun() {
        Log.d(TAG, "Stop requested: phase=${state.value.phase}, run=${state.value.run.status}")
        active?.takeIf { !it.closing }?.coordinator?.stop()
    }

    @MainThread
    fun setTargetVisible(visible: Boolean) {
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
        if (!state.value.isLoaded || state.value.settingsSaving || values.isEmpty() ||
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
            settingReader = { key ->
                session.store.readSetting(document.id, declarations[key] ?: error("Unknown macro setting: $key"))
            },
        ) {
            check(session.allowed.get() && runAllowed() && ScreenProofReservation.isOwnedBy(session.owner)) {
                "This macro run no longer accepts host commands."
            }
            check(session.targetVisible.get()) { "The controlled diagnostic target is no longer visible." }
            check(accessibilityConnection.isServiceStarted()) { "Macrion's accessibility service is unavailable." }
            check(displayConfig.displayConfig.sizePx == session.dimensions) { "The captured display geometry changed." }
        }
        val controller = PythonWorkerProofController(this, capabilityExecutor = capabilities)
        return object : OverlayMacroProofRun {
            override val state: StateFlow<PythonWorkerProofState> = controller.state
            override suspend fun start() {
                capabilities.initialize()
                check(runAllowed()) { "The macro run stopped during preparation." }
                controller.runAuthored(document.draft.source, document.screenProofWorkerMetadataJson())
            }
            override fun stop() = controller.stop()
            override suspend fun stopAndDrain() {
                controller.stopAndDrainCapabilities()
                check(withTimeoutOrNull(WORKER_STOP_TIMEOUT_MS) { controller.state.first { !it.isActive } } != null) {
                    "The Python worker has not confirmed shutdown."
                }
            }
            override suspend fun close() {
                controller.close()
                capabilities.close()
            }
        }
    }

    private suspend fun awaitFirstFrame(session: LoadedSession) {
        val deadline = SystemClock.elapsedRealtime() + CAPTURE_START_TIMEOUT_MS
        while (session.allowed.get() && SystemClock.elapsedRealtime() < deadline) {
            val frame = withContext(nativeDispatcher) { recorder.acquireLatestBitmap() }
            if (frame != null) {
                check(frame.width == session.dimensions.x && frame.height == session.dimensions.y) {
                    "Captured geometry does not match the diagnostic display."
                }
                return
            }
            delay(20L)
        }
        error("Screen capture did not provide a frame within two seconds.")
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
                    withContext(nativeDispatcher) { recorder.stopProjection() }
                    displayConfig.removeOrientationListener(session.orientationListener)
                    displayConfig.stopMonitoring()
                    session.ready.recycle()
                    session.done.recycle()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    ScreenProofReservation.release(session.owner)
                    if (active === session) {
                        active = null
                        mutableState.value = mutableState.value.copy(
                            phase = if (session.error == null) OverlayMacroProofPhase.EMPTY else OverlayMacroProofPhase.ERROR,
                            run = session.coordinator.state.value.worker,
                            settingsSaving = false,
                        )
                        event("Worker, capture and overlay released; another scenario can load.")
                    }
                    stopSelf()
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
            settings = document.draft.settings, chosenValues = document.settingValues(),
        )
    }

    private fun reportLoadFailure(message: String) {
        mutableState.value = mutableState.value.copy(phase = OverlayMacroProofPhase.ERROR, events = listOf(message))
    }

    private fun event(message: String) {
        Log.d(TAG, message)
        mutableState.value = mutableState.value.copy(events = (mutableState.value.events + message).takeLast(MAX_EVENTS))
    }

    private fun createNotification(): android.app.Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Advanced overlay proof", NotificationManager.IMPORTANCE_LOW),
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Macrion Advanced overlay proof")
            .setContentText("Capture is loaded. Use the live overlay to Play, Stop or Close.")
            .setOngoing(true).setOnlyAlertOnce(true).build()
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
        val macroId: String,
        val store: AdvancedMacroStore,
    ) {
        val allowed = AtomicBoolean(true)
        val targetVisible = AtomicBoolean(true)
        lateinit var ready: Bitmap
        lateinit var done: Bitmap
        lateinit var coordinator: OverlayMacroProofRunCoordinator
        var lastDocument: AdvancedMacroDocument? = null
        var overlayContext: android.content.Context? = null
        var preparation: Job? = null
        var observation: Job? = null
        var accessibilityObservation: Job? = null
        var cleanup: Job? = null
        var settingsUpdate: Job? = null
        var closing = false
        var error: String? = null
        val orientationListener: (android.content.Context) -> Unit = {
            if (active === this && !closing) finish(this, "Display orientation changed; load the macro again.")
        }
    }

    private companion object {
        const val TAG = "AdvancedOverlayProof"
        const val CHANNEL_ID = "advanced_overlay_proof"
        const val NOTIFICATION_ID = 2
        const val CAPTURE_START_TIMEOUT_MS = 2_000L
        const val WORKER_STOP_TIMEOUT_MS = 5_000L
        const val OVERLAY_STOP_TIMEOUT_MS = 5_000L
        const val MAX_EVENTS = 60
    }
}
