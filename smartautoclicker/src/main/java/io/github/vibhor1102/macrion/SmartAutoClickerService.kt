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
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.domain.QuickSettingsTileRepository

import dagger.hilt.android.AndroidEntryPoint
import java.io.FileDescriptor
import java.io.PrintWriter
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
    @Inject lateinit var overlayManager: OverlayManager
    @Inject lateinit var displayConfigManager: DisplayConfigManager
    @Inject lateinit var smartProcessingRepository: SmartProcessingRepository
    @Inject lateinit var smartRepository: IRepository
    @Inject lateinit var simpleRepository: IDumbRepository
    @Inject lateinit var dumbEngine: DumbEngine
    @Inject lateinit var bitmapManager: BitmapRepository
    @Inject lateinit var qualityRepository: QualityRepository
    @Inject lateinit var qualityMetricsMonitor: QualityMetricsMonitor
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var externalLaunchRepository: ExternalLaunchRepository
    @Inject lateinit var quickSettingsTileRepository: QuickSettingsTileRepository
    @Inject lateinit var appComponentsProvider: AppComponentsProvider
    @Inject lateinit var actionExecutor: AndroidActionExecutor
    @Inject lateinit var debuggingRepository: DebuggingRepository
    @Inject lateinit var tutorialRepository: TutorialRepository

    private var localSession: LocalService? = null
    @Volatile
    private var semanticEventSink: ((eventType: Int, windowId: Int, packageName: CharSequence?) -> Unit)? = null
    private var previousEventTypes: Int? = null

    /**
     * Registers a metadata-only event sink while an opt-in zero-capture semantic session is active.
     * Dynamically enables event delivery on the existing AccessibilityServiceInfo only while active
     * and restores the previous mask on clear, keeping default-off overhead at zero.
     */
    fun setSemanticEventSink(sink: ((eventType: Int, windowId: Int, packageName: CharSequence?) -> Unit)?) {
        semanticEventSink = sink
        val info = serviceInfo ?: return
        if (sink != null) {
            if (previousEventTypes == null) previousEventTypes = info.eventTypes
            info.eventTypes = info.eventTypes or
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_SCROLLED or
                AccessibilityEvent.TYPE_VIEW_FOCUSED
            serviceInfo = info
        } else {
            previousEventTypes?.let { restored ->
                info.eventTypes = restored
                serviceInfo = info
                previousEventTypes = null
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()

        val previousSession = localServiceConnection.getLocalService()
        if (previousSession != null && previousSession === localSession) return
        if (previousSession != null) {
            releaseConnection(previousSession)
        } else if (!overlayManager.isEmpty() || smartProcessingRepository.scenarioId.value != null ||
            !smartProcessingRepository.isFullyStopped() || dumbEngine.isInitialized()
        ) {
            // A service can disappear while the process and its singleton engines survive.
            Log.w(TAG, "Resetting stale scenario state after accessibility service reconnect")
            cleanup("release Simple processing", dumbEngine::release)
            cleanup("close scenario overlays") { overlayManager.closeAll(this) }
            cleanup("stop screen capture", smartProcessingRepository::stopScreenRecord)
            releaseLocalScenarioResources()
        }

        qualityMetricsMonitor.onServiceConnected()
        actionExecutor.init(this) { service ->
            // Do not retain this service through the singleton executor's failure callback.
            (service as SmartAutoClickerService).onGestureExecutionFailed()
        }

        val session = LocalService(
            context = this,
            overlayManager = overlayManager,
            appComponentsProvider = appComponentsProvider,
            smartProcessingRepository = smartProcessingRepository,
            smartRepository = smartRepository,
            simpleRepository = simpleRepository,
            dumbEngine = dumbEngine,
            settingsRepository = settingsRepository,
            debuggingRepository = debuggingRepository,
            tutorialRepository = tutorialRepository,
            onStart = ::onLocalServiceStarted,
            onScenarioChanged = ::onLocalScenarioChanged,
            onScenarioStateChanged = externalLaunchRepository::notifyScenarioStateChanged,
            onStop = ::releaseLocalScenarioResources,
            onAccessibilityLoss = ::releaseLocalScenarioResources,
        )
        localSession = session
        localServiceConnection.onAccessibilityServiceStarted(session)
    }

    private fun onGestureExecutionFailed() {
        if (smartProcessingRepository.isDetectionActive()) smartProcessingRepository.stopDetection()
        if (dumbEngine.isRunning.value) dumbEngine.stopDumbScenario()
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
        setSemanticEventSink(null)
        val session = localSession ?: return
        localSession = null
        releaseConnection(session)
    }

    private fun releaseConnection(session: LocalAccessibilityService) {
        if (!localServiceConnection.onAccessibilityServiceStopped(session)) return

        cleanup("shut down the accessibility session", session::shutdownForAccessibilityLoss)
        cleanup("publish the disconnected state", externalLaunchRepository::notifyScenarioStateChanged)
        cleanup("record accessibility disconnect", qualityMetricsMonitor::onServiceUnbind)
        cleanup("clear the Android action executor", actionExecutor::clear)
    }

    private fun onLocalServiceStarted(scenarioId: Long, isSmart: Boolean, serviceNotification: Notification?) {
        qualityMetricsMonitor.onServiceForegroundStart()

        serviceNotification?.let {
            startForegroundMediaProjectionServiceCompat(NotificationIds.FOREGROUND_SERVICE_NOTIFICATION_ID, it)
        }
        requestFilterKeyEvents(true)

        displayConfigManager.startMonitoring(this)
        if (isSmart) quickSettingsTileRepository.rememberScenario(scenarioId = scenarioId, isSmart = isSmart)
    }

    private fun releaseLocalScenarioResources() {
        cleanup("record the end of the foreground session", qualityMetricsMonitor::onServiceForegroundEnd)
        cleanup("reset Android actions", actionExecutor::resetState)
        cleanup("release key filtering") { requestFilterKeyEvents(false) }
        cleanup("stop the foreground service") { stopForeground(STOP_FOREGROUND_REMOVE) }
        cleanup("stop display monitoring", displayConfigManager::stopMonitoring)
        cleanup("clear cached bitmaps", bitmapManager::clearCache)
    }

    private inline fun cleanup(description: String, action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            Log.e(TAG, "Could not $description", error)
        }
    }

    private fun onLocalScenarioChanged(scenarioId: Long, isSmart: Boolean) {
        quickSettingsTileRepository.rememberScenario(scenarioId = scenarioId, isSmart = isSmart)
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
                bitmapManager.clearCache()
            }
        }
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean =
        localSession?.takeIf { it === localServiceConnection.getLocalService() }?.onKeyEvent(event) ?: super.onKeyEvent(event)

    /**
     * Dump the state of the service via adb.
     * adb shell "dumpsys activity service io.github.vibhor1102.macrion"
     */
    override fun dump(fd: FileDescriptor?, writer: PrintWriter?, args: Array<out String>?) {
        if (writer == null) return

        writer.append("* SmartAutoClickerService:").println()
        writer.append(Dumpable.DUMP_DISPLAY_TAB)
            .append("- isStarted=").append("${localServiceConnection.isServiceStarted()}; ")
            .println()

        displayConfigManager.dump(writer)
        bitmapManager.dump(writer)
        overlayManager.dump(writer)
        smartProcessingRepository.dump(writer)
        dumbEngine.dump(writer)
        actionExecutor.dump(writer)
        qualityRepository.dump(writer)
    }

    override fun onInterrupt() { /* Unused */ }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val sink = semanticEventSink ?: return
        event ?: return
        // Forward metadata only; never read or log AccessibilityEvent.text here.
        sink(event.eventType, event.windowId, event.packageName)
    }
}

/** Tag for the logs. */
private const val TAG = "SmartAutoClickerService"
