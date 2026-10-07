/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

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
import androidx.annotation.MainThread
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.core.base.extensions.startForegroundMediaProjectionServiceCompat
import io.github.vibhor1102.macrion.core.common.accessibility.domain.LocalAccessibilityServiceConnection
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
import org.json.JSONArray
import org.json.JSONObject

/** Host capabilities for a controlled foreground target. Authored Python executes only in the worker. */
@AndroidEntryPoint
internal class ScreenProofHostService : Service() {
    @Inject lateinit var recorder: DisplayRecorder
    @Inject lateinit var actions: AndroidActionExecutor
    @Inject lateinit var displayConfig: DisplayConfigManager
    @Inject lateinit var accessibilityConnection: LocalAccessibilityServiceConnection

    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val nativeDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Macrion-screen-proof").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val mutableState = MutableStateFlow(PythonWorkerProofState())
    val state: StateFlow<PythonWorkerProofState> = mutableState.asStateFlow()
    private val localBinder = LocalBinder()
    private var active: Session? = null
    private var destroyed = false

    inner class LocalBinder : Binder() {
        val service: ScreenProofHostService get() = this@ScreenProofHostService
    }

    override fun onBind(intent: Intent): IBinder = localBinder

    override fun onUnbind(intent: Intent?): Boolean {
        stop()
        return super.onUnbind(intent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (active == null) stopSelf(startId)
        return START_NOT_STICKY
    }

    @MainThread
    fun start(
        resultCode: Int,
        data: Intent,
        readyBitmap: Bitmap,
        doneBitmap: Bitmap,
        targetArea: Rect,
        displaySize: Point,
        reservationOwner: Any,
        authored: AdvancedMacroDocument? = null,
        store: AdvancedMacroStore? = null,
    ) {
        if (destroyed || active != null) return
        if (!ScreenProofReservation.isOwnedBy(reservationOwner)) {
            mutableState.value = PythonWorkerProofState(
                status = PythonWorkerProofStatus.ERROR,
                events = listOf("The diagnostic screen was not reserved; start the proof again."),
            )
            return
        }
        val unavailable = ScreenProofReservation.unavailableReason(this, ignoreReservation = true)
        if (unavailable != null) {
            ScreenProofReservation.release(reservationOwner)
            mutableState.value = PythonWorkerProofState(status = PythonWorkerProofStatus.ERROR, events = listOf(unavailable))
            return
        }

        val dimensions = Point(displaySize)
        val frozen = authored?.copy(
            draft = authored.draft.copy(
                imageTargets = authored.draft.imageTargets.toList(),
                settings = authored.draft.settings.toList(),
            ),
            chosenValues = authored.chosenValues.toMap(),
        )
        val session = Session(reservationOwner, dimensions, frozen)
        try {
            require(frozen == null || store != null) { "The authored macro's settings store is unavailable." }
            val declarations = frozen?.draft?.settings?.associateBy { it.key }.orEmpty()
            val settingReader: (suspend (String) -> AdvancedSettingValue)? = if (frozen == null) null else { key ->
                val declaration = declarations[key] ?: throw IllegalArgumentException("Unknown macro setting: $key")
                checkNotNull(store).readSetting(frozen.id, declaration)
            }
            session.snapshotJson = frozen?.workerMetadataJson()
            session.capabilities = ScreenProofCapabilities(
                recorder, actions, nativeDispatcher, readyBitmap, doneBitmap, targetArea, dimensions,
                ownedImageTargets = frozen?.draft?.imageTargets,
                settingReader = settingReader,
            ) {
                check(session.allowed.get() && ScreenProofReservation.isOwnedBy(session.reservationOwner)) {
                    "The diagnostic screen session has ended."
                }
                check(accessibilityConnection.isServiceStarted()) { "Macrion's accessibility service is unavailable." }
                check(displayConfig.displayConfig.sizePx == dimensions) {
                    "Display geometry changed; start the screen proof again."
                }
            }
            session.controller = PythonWorkerProofController(this, capabilityExecutor = session.capabilities)
        } catch (error: Exception) {
            ScreenProofReservation.release(reservationOwner)
            mutableState.value = PythonWorkerProofState(
                status = PythonWorkerProofStatus.ERROR,
                events = listOf("Unable to prepare the diagnostic targets: ${error.message}"),
            )
            return
        }
        active = session
        mutableState.value = PythonWorkerProofState(
            status = PythonWorkerProofStatus.STARTING,
            program = if (frozen == null) PythonWorkerProofProtocol.PROGRAM_SCREEN_ROUNDTRIP
                else PythonWorkerProofProtocol.PROGRAM_AUTHORED,
            events = listOf("Starting host capture for the diagnostic target."),
        )

        try {
            ContextCompat.startForegroundService(this, Intent(this, ScreenProofHostService::class.java))
            startForegroundMediaProjectionServiceCompat(NOTIFICATION_ID, createNotification())
            displayConfig.startMonitoring(this)
            displayConfig.addOrientationListener(session.orientationListener)
            check(displayConfig.displayConfig.sizePx == dimensions) { "Display geometry changed before capture started." }
        } catch (error: Exception) {
            finish(session, PythonWorkerProofStatus.ERROR, "Unable to start capture: ${error.message}")
            return
        }

        session.observationJob = scope.launch {
            session.controller.state.collect { workerState ->
                if (active !== session || !session.workerStarted || session.closing) return@collect
                mutableState.value = workerState.copy(events = (session.captureEvents + workerState.events).takeLast(MAX_EVENTS))
                when (workerState.status) {
                    PythonWorkerProofStatus.COMPLETED, PythonWorkerProofStatus.ERROR, PythonWorkerProofStatus.STOPPED ->
                        finish(session, workerState.status, "Releasing host capture and detection resources.")
                    else -> Unit
                }
            }
        }
        session.accessibilityJob = scope.launch {
            accessibilityConnection.localServiceFlow.collect { service ->
                if (service == null && active === session && !session.closing) {
                    finish(session, PythonWorkerProofStatus.ERROR, "Macrion's accessibility service disconnected.")
                }
            }
        }
        session.initializationJob = scope.launch {
            try {
                session.capabilities.initialize()
                recorder.startProjection(resultCode, data) {
                    scope.launch {
                        if (active === session && !session.closing) {
                            finish(session, PythonWorkerProofStatus.ERROR, "Screen capture permission ended.")
                        }
                    }
                }
                check(session.allowed.get()) { "The diagnostic screen session has ended." }
                withContext(nativeDispatcher) { recorder.startScreenRecord(dimensions) }
                awaitFirstFrame(session)
                check(session.allowed.get()) { "The diagnostic screen session has ended." }
                session.captureEvents = listOf("Host capture is ready; native image matching uses the live display.")
                session.workerStarted = true
                if (session.authored == null) {
                    session.controller.run(PythonWorkerProofProtocol.PROGRAM_SCREEN_ROUNDTRIP)
                } else {
                    session.controller.runAuthored(session.authored.draft.source, checkNotNull(session.snapshotJson))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!session.closing) finish(session, PythonWorkerProofStatus.ERROR, "Capture preparation failed: ${error.message}")
            }
        }
    }

    private suspend fun awaitFirstFrame(session: Session) {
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

    @MainThread
    fun stop() {
        active?.let { session ->
            if (!session.closing) finish(session, PythonWorkerProofStatus.STOPPED, "Stop requested; host commands are rejected.")
            else if (session.cleanupJob?.isActive != true) beginCleanup(session)
        }
    }

    @MainThread
    fun close() = stop()

    private fun finish(session: Session, outcome: PythonWorkerProofStatus, event: String) {
        if (active !== session || session.closing) return
        // Invalidate capabilities before stopping Python. Queued host operations must never outlive this run.
        session.allowed.set(false)
        session.closing = true
        session.outcome = outcome
        mutableState.value = mutableState.value.copy(
            status = PythonWorkerProofStatus.STOPPING,
            events = (mutableState.value.events + event).takeLast(MAX_EVENTS),
        )
        session.controller.stop()
        beginCleanup(session)
    }

    private fun beginCleanup(session: Session) {
        session.cleanupJob = scope.launch {
            try {
                withContext(NonCancellable) {
                    session.initializationJob?.cancelAndJoin()
                    session.controller.stopAndDrainCapabilities()
                    check(withTimeoutOrNull(WORKER_STOP_TIMEOUT_MS) {
                        session.controller.state.first { !it.isActive }
                    } != null) { "The Python worker has not confirmed shutdown." }
                    session.controller.close()
                    session.observationJob?.cancelAndJoin()
                    session.accessibilityJob?.cancelAndJoin()
                    session.capabilities.close()
                    recorder.stopProjection()
                    displayConfig.removeOrientationListener(session.orientationListener)
                    displayConfig.stopMonitoring()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    ScreenProofReservation.release(session.reservationOwner)
                    if (active === session) {
                        active = null
                        mutableState.value = mutableState.value.copy(
                            status = session.outcome,
                            events = (mutableState.value.events + "Host resources released; another proof can start.").takeLast(MAX_EVENTS),
                        )
                    }
                    stopSelf()
                }
            } catch (error: Exception) {
                // Keep the reservation and Start blocked if cleanup could not prove capture was released.
                mutableState.value = mutableState.value.copy(
                    status = PythonWorkerProofStatus.STOPPING,
                    events = (mutableState.value.events + "Host cleanup failed: ${error.message}. Stop can retry.").takeLast(MAX_EVENTS),
                )
            } finally {
                if (destroyed && active == null) dispose()
            }
        }
    }

    private fun createNotification(): android.app.Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Screen execution proof", NotificationManager.IMPORTANCE_LOW),
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Macrion screen execution proof")
            .setContentText("Capturing the diagnostic target. Stop from the proof screen.")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    override fun onDestroy() {
        destroyed = true
        stop()
        if (active == null) dispose()
        super.onDestroy()
    }

    private fun dispose() {
        nativeDispatcher.close()
        scope.cancel()
    }

    private inner class Session(
        val reservationOwner: Any,
        val dimensions: Point,
        val authored: AdvancedMacroDocument?,
    ) {
        val allowed = AtomicBoolean(true)
        lateinit var capabilities: ScreenProofCapabilities
        lateinit var controller: PythonWorkerProofController
        var snapshotJson: String? = null
        var initializationJob: Job? = null
        var observationJob: Job? = null
        var accessibilityJob: Job? = null
        var cleanupJob: Job? = null
        var workerStarted = false
        var closing = false
        var captureEvents: List<String> = emptyList()
        var outcome = PythonWorkerProofStatus.STOPPED
        val orientationListener: (android.content.Context) -> Unit = {
            if (active === this && !closing) {
                finish(this, PythonWorkerProofStatus.ERROR, "Display orientation changed; start the screen proof again.")
            }
        }
    }

    /** Metadata describes only this Play's declarations; chosen values are requested live from the host. */
    private fun AdvancedMacroDocument.workerMetadataJson(): String = JSONObject()
        .put("id", id).put("revision", revision).put("name", draft.name)
        .put("targets", JSONArray(draft.imageTargets.map { it.id }))
        .put("settings", JSONObject().also { values ->
            draft.settings.forEach { declaration ->
                values.put(declaration.key, declaration.defaultValue.asScreenProofJsonValue())
            }
        }).toString()

    private companion object {
        const val CHANNEL_ID = "advanced_screen_proof"
        const val NOTIFICATION_ID = 2
        const val CAPTURE_START_TIMEOUT_MS = 2_000L
        const val WORKER_STOP_TIMEOUT_MS = 5_000L
        const val MAX_EVENTS = 60
    }
}
