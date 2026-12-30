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
package io.github.vibhor1102.macrion

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.content.Intent
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast

import io.github.vibhor1102.macrion.compat.requestFilterKeyEvents
import io.github.vibhor1102.macrion.compat.startForegroundMediaProjectionServiceCompat
import io.github.vibhor1102.macrion.core.base.Dumpable
import io.github.vibhor1102.macrion.core.base.data.AppComponentsProvider
import io.github.vibhor1102.macrion.core.base.notifications.NotificationIds
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.session.domain.LocalAccessibilityService
import io.github.vibhor1102.macrion.core.session.domain.LocalAccessibilityServiceConnection
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.common.quality.domain.QualityMetricsMonitor
import io.github.vibhor1102.macrion.core.common.quality.domain.QualityRepository
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.localservice.LocalService
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.feature.externallaunch.domain.ExternalLaunchRepository
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.domain.QuickSettingsTileSelectionStore

import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import java.io.FileDescriptor
import java.io.PrintWriter
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

/**
 * AccessibilityService implementation for the SmartAutoClicker.
 *
 * Started automatically by Android once the user has defined this service has an accessibility service, it provides
 * an API to start and stop the DetectorEngine correctly in order to display the overlay UI and record the screen for
 * clicks detection.
 * This API is offered through the [LocalService] class, which is instantiated in the
 * [LocalAccessibilityServiceConnection] object. This system is used instead of the usual binder interface because
 * an [AccessibilityService] already has its own binder, and it can't be changed. To access this local service,
 * use [LocalAccessibilityServiceConnection].
 *
 * We need this service to be an accessibility service in order to inject the detected event on the currently
 * displayed activity. This injection is made by the [dispatchGesture] method, which is called everytime an event has
 * been detected.
 */
@AndroidEntryPoint
class SmartAutoClickerService : AccessibilityService() {

    @Inject lateinit var localServiceConnection: LocalAccessibilityServiceConnection
    @Inject lateinit var overlayManager: Lazy<OverlayManager>
    @Inject lateinit var displayConfigManager: Lazy<DisplayConfigManager>
    @Inject lateinit var smartProcessingRepository: Lazy<SmartProcessingRepository>
    @Inject lateinit var smartRepository: Lazy<IRepository>
    @Inject lateinit var simpleRepository: Lazy<IDumbRepository>
    @Inject lateinit var dumbEngine: Lazy<DumbEngine>
    @Inject lateinit var bitmapManager: Lazy<BitmapRepository>
    @Inject lateinit var qualityRepository: Lazy<QualityRepository>
    @Inject lateinit var qualityMetricsMonitor: Lazy<QualityMetricsMonitor>
    @Inject lateinit var settingsRepository: Lazy<SettingsRepository>
    @Inject lateinit var externalLaunchRepository: Lazy<ExternalLaunchRepository>
    @Inject lateinit var quickSettingsTileSelectionStore: Lazy<QuickSettingsTileSelectionStore>
    @Inject lateinit var appComponentsProvider: AppComponentsProvider
    @Inject lateinit var actionExecutor: Lazy<AndroidActionExecutor>
    @Inject lateinit var debuggingRepository: Lazy<DebuggingRepository>
    @Inject lateinit var tutorialRepository: Lazy<TutorialRepository>

    private var localSession: LocalService? = null
    private var actionExecutorInitialized = false
    private var displayMonitoringActive = false
    private var foregroundStarted = false
    private var hasActivatedScenario = false
    private var smartActivated = false
    private var dumbActivated = false

    override fun onServiceConnected() {
        super.onServiceConnected()

        val previousSession = localServiceConnection.getLocalService()
        if (previousSession != null && previousSession === localSession) return
        if (previousSession != null) {
            releaseConnection(previousSession)
        } else if (hasEverActivatedScenario.get() && (
            !overlayManager.get().isEmpty() || smartProcessingRepository.get().scenarioId.value != null ||
                !smartProcessingRepository.get().isFullyStopped() || dumbEngine.get().isInitialized()
            )
        ) {
            // A service can disappear while the process and its singleton engines survive.
            Log.w(TAG, "Resetting stale scenario state after accessibility service reconnect")
            cleanup("release Simple processing") { dumbEngine.get().release() }
            cleanup("close scenario overlays") { overlayManager.get().closeAll(this) }
            cleanup("stop screen capture") { smartProcessingRepository.get().stopScreenRecord() }
            releaseLocalScenarioResources(forceAll = true)
        }

        qualityMetricsMonitor.get().onServiceConnected()

        val session = LocalService.lazy(
            context = this,
            overlayManager = overlayManager::get,
            appComponentsProvider = appComponentsProvider,
            smartProcessingRepository = smartProcessingRepository::get,
            smartRepository = smartRepository::get,
            simpleRepository = simpleRepository::get,
            dumbEngine = dumbEngine::get,
            settingsRepository = settingsRepository::get,
            debuggingRepository = debuggingRepository::get,
            tutorialRepository = tutorialRepository::get,
            hasEverActivatedSmart = hasEverActivatedSmart::get,
            hasEverActivatedDumb = hasEverActivatedDumb::get,
            hasEverActivatedOverlay = hasEverActivatedScenario::get,
            onStart = ::onLocalServiceStarted,
            onScenarioChanged = ::onLocalScenarioChanged,
            onScenarioStateChanged = {
                if (hasActivatedScenario) externalLaunchRepository.get().notifyScenarioStateChanged()
            },
            onStop = ::releaseLocalScenarioResources,
            onAccessibilityLoss = ::releaseLocalScenarioResources,
        )
        localSession = session
        localServiceConnection.onAccessibilityServiceStarted(session)
    }

    private fun ensureActionExecutorInitialized() {
        if (actionExecutorInitialized) return
        actionExecutorInitialized = true
        actionExecutor.get().init(this) { service ->
            // Do not retain this service through the singleton executor's failure callback.
            (service as SmartAutoClickerService).onGestureExecutionFailed()
        }
    }

    private fun onGestureExecutionFailed() {
        if (smartActivated && smartProcessingRepository.get().isDetectionActive()) {
            smartProcessingRepository.get().stopDetection()
        }
        if (dumbActivated && dumbEngine.get().isRunning.value) {
            dumbEngine.get().stopDumbScenario()
        }
        Toast.makeText(
            this,
            io.github.vibhor1102.macrion.core.ui.R.string.message_gesture_execution_paused,
            Toast.LENGTH_LONG,
        ).show()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnectLocalSession()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        try {
            disconnectLocalSession()
        } finally {
            super.onDestroy()
        }
    }

    private fun disconnectLocalSession() {
        val session = localSession ?: return
        localSession = null
        releaseConnection(session)
    }

    private fun releaseConnection(session: LocalAccessibilityService) {
        if (!localServiceConnection.onAccessibilityServiceStopped(session)) return

        cleanup("shut down the accessibility session", session::shutdownForAccessibilityLoss)
        if (hasActivatedScenario) {
            cleanup("publish the disconnected state") { externalLaunchRepository.get().notifyScenarioStateChanged() }
        }
        cleanup("record accessibility disconnect") { qualityMetricsMonitor.get().onServiceUnbind() }
        if (actionExecutorInitialized) {
            actionExecutorInitialized = false
            cleanup("clear the Android action executor") { actionExecutor.get().clear() }
        }
    }

    private fun onLocalServiceStarted(scenarioId: Long, isSmart: Boolean, serviceNotification: Notification?) {
        hasEverActivatedScenario.set(true)
        hasActivatedScenario = true
        if (isSmart) {
            hasEverActivatedSmart.set(true)
            smartActivated = true
        } else {
            hasEverActivatedDumb.set(true)
            dumbActivated = true
        }
        foregroundStarted = true
        ensureActionExecutorInitialized()
        qualityMetricsMonitor.get().onServiceForegroundStart()

        serviceNotification?.let {
            startForegroundMediaProjectionServiceCompat(NotificationIds.FOREGROUND_SERVICE_NOTIFICATION_ID, it)
        }
        requestFilterKeyEvents(true)

        displayMonitoringActive = true
        displayConfigManager.get().startMonitoring(this)
        if (isSmart) quickSettingsTileSelectionStore.get().rememberScenario(scenarioId = scenarioId, isSmart = isSmart)
    }

    private fun releaseLocalScenarioResources() = releaseLocalScenarioResources(forceAll = false)

    private fun releaseLocalScenarioResources(forceAll: Boolean) {
        if (forceAll || foregroundStarted) {
            foregroundStarted = false
            cleanup("record the end of the foreground session") { qualityMetricsMonitor.get().onServiceForegroundEnd() }
        }
        if (forceAll || actionExecutorInitialized) {
            cleanup("reset Android actions") { actionExecutor.get().resetState() }
        }
        cleanup("release key filtering") { requestFilterKeyEvents(false) }
        cleanup("stop the foreground service") { stopForeground(STOP_FOREGROUND_REMOVE) }
        if (forceAll || displayMonitoringActive) {
            displayMonitoringActive = false
            cleanup("stop display monitoring") { displayConfigManager.get().stopMonitoring() }
        }
        if (forceAll || smartActivated) {
            cleanup("clear cached bitmaps") { bitmapManager.get().clearCache() }
        }
    }

    private inline fun cleanup(description: String, action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            Log.e(TAG, "Could not $description", error)
        }
    }

    private fun onLocalScenarioChanged(scenarioId: Long, isSmart: Boolean) {
        quickSettingsTileSelectionStore.get().rememberScenario(scenarioId = scenarioId, isSmart = isSmart)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)

        // UI_HIDDEN is ignored: it is sent each time the scenario activity closes, which isn't memory pressure.
        when (level) {
            TRIM_MEMORY_RUNNING_LOW,
            TRIM_MEMORY_RUNNING_CRITICAL,
            TRIM_MEMORY_BACKGROUND,
            TRIM_MEMORY_MODERATE,
            TRIM_MEMORY_COMPLETE -> {
                Log.i(TAG, "Trimming memory, level=$level")
                if (smartActivated) {
                    bitmapManager.get().clearCache()
                }
            }
        }
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean =
        if (hasActivatedScenario) {
            localSession?.takeIf { it === localServiceConnection.getLocalService() }?.onKeyEvent(event)
                ?: super.onKeyEvent(event)
        } else {
            super.onKeyEvent(event)
        }

    /**
     * Dump the state of the service via adb.
     * adb shell "dumpsys activity service io.github.vibhor1102.macrion"
     */
    override fun dump(fd: FileDescriptor?, writer: PrintWriter?, args: Array<out String>?) {
        if (writer == null) return

        writer.append("* SmartAutoClickerService:").println()
        writer.append(Dumpable.DUMP_DISPLAY_TAB)
            .append("- isStarted=").append("${localServiceConnection.isServiceStarted()}; ")
            .append("hasActivatedScenario=$hasActivatedScenario; ")
            .println()

        if (!hasEverActivatedScenario.get()) {
            writer.append(Dumpable.DUMP_DISPLAY_TAB)
                .append("- scenario subsystems: not initialized (idle)")
                .println()
            return
        }

        displayConfigManager.get().dump(writer)
        if (smartActivated) bitmapManager.get().dump(writer)
        overlayManager.get().dump(writer)
        if (smartActivated) smartProcessingRepository.get().dump(writer)
        if (dumbActivated) dumbEngine.get().dump(writer)
        if (actionExecutorInitialized) actionExecutor.get().dump(writer)
        qualityRepository.get().dump(writer)
    }

    override fun onInterrupt() { /* Unused */ }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) { /* Unused */ }

    companion object {
        /** Tracks whether any scenario has been activated in this OS process so idle reconnects skip eager engine checks. */
        internal val hasEverActivatedScenario = AtomicBoolean(false)
        internal val hasEverActivatedSmart = AtomicBoolean(false)
        internal val hasEverActivatedDumb = AtomicBoolean(false)
    }
}

/** Tag for the logs. */
private const val TAG = "SmartAutoClickerService"
