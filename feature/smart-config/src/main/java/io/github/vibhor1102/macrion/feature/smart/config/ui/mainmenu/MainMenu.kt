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
package io.github.vibhor1102.macrion.feature.smart.config.ui.mainmenu
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

import android.app.Dialog
import android.graphics.Region
import android.os.Build
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.View
import androidx.core.view.isVisible

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle

import io.github.vibhor1102.macrion.core.base.StopPlaybackKeyHandler
import io.github.vibhor1102.macrion.core.common.tutorial.navigation.TutorialNavigator
import io.github.vibhor1102.macrion.core.common.tutorial.navigation.getTutorialNavigator
import io.github.vibhor1102.macrion.core.common.overlays.base.viewModels
import io.github.vibhor1102.macrion.core.common.overlays.dialog.awaitCurrentOverlay
import io.github.vibhor1102.macrion.core.common.overlays.dialog.showAsOwnedOverlay
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenu
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.Tip
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredOverlayType
import io.github.vibhor1102.macrion.core.settings.domain.model.ToolbarAutoHideSettings
import io.github.vibhor1102.macrion.core.ui.compose.createMacrionMessageDialog
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.di.ScenarioConfigViewModelsEntryPoint
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.starters.requestScreenCapture
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.text.alphabet.AlphabetActivity
import io.github.vibhor1102.macrion.feature.smart.config.ui.mainmenu.debugging.LiveDebuggingUiState
import io.github.vibhor1102.macrion.feature.smart.config.ui.mainmenu.debugging.LiveDebuggingViewModel
import io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.ScenarioDialog
import io.github.vibhor1102.macrion.core.ui.compose.AnimatedPlayPauseIcon

import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableStateOf
import android.widget.Toast

/**
 * [OverlayMenu] implementation for displaying the main menu overlay.
 *
 * This is the menu displayed once the service is started via the [io.github.vibhor1102.macrion.scenarios.ScenarioActivity]
 * once the user has selected a scenario to be used. It allows the user to start the detection on the currently loaded
 * scenario, as well as editing the attached list of events.
 *
 * There is no overlay views attached to this overlay menu, meaning that the user will always be able to clicks on the
 * Activities displayed below it.
 */
class MainMenu(
    private val onStopClicked: () -> Unit,
    private val onOpenHomeClicked: () -> Unit,
    private val onSwitchScenarioClicked: () -> Unit,
    private val isSwitchButtonInitiallyVisible: Boolean,
    private val isHomeButtonInitiallyVisible: Boolean,
    private val shouldConfirmStop: suspend () -> Boolean,
) : OverlayMenu() {

    override val isDragToDismissEnabled: Boolean = true

    override fun onTuckedDismiss() {
        onStopClicked()
    }

    override fun tutorialMonitoringTag(): String = MonitoredOverlayType.MAIN_MENU.name

    /** The view model for this menu. */
    private val viewModel: MainMenuModel by viewModels(
        entryPoint = ScenarioConfigViewModelsEntryPoint::class.java,
        creator = { mainMenuViewModel() },
    )

    /** The view model for the live debugging. */
    private val debuggingViewModel: LiveDebuggingViewModel by viewModels(
        entryPoint = ScenarioConfigViewModelsEntryPoint::class.java,
        creator = { liveDebuggingViewModel() },
    )

    private val tutorialNavigator: TutorialNavigator by lazy {
        context.getTutorialNavigator()
    }

    private var hasReceivedSwitchVisibility = false
    private val warningDialogs = mutableMapOf<Int, Dialog>()

    private lateinit var viewBinding: MainMenuViews
    private var liveDebugUiState by mutableStateOf<LiveDebuggingUiState?>(null)
    private var isDetecting by mutableStateOf(false)
    private var toolbarAutoHideSettings = ToolbarAutoHideSettings()
    private var autoHideJob: Job? = null
    /** The coroutine job for the observable used in debug mode. Null when not in debug mode. */
    private var debugObservableJob: Job? = null

    /**
     * Reused state for defining the tools-only touchable region on Android 13 and newer.
     * Older Android versions retain the original whole-window touch behavior.
     */
    private val menuItemsLocationInWindow = IntArray(2)
    private val toolsTouchableRegion = Region()
    private val updateTouchableRegion = Runnable {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return@Runnable

        if (isMenuTucked) {
            viewBinding.root.rootSurfaceControl?.setTouchableRegion(null)
            return@Runnable
        }

        viewBinding.menuItems.getLocationInWindow(menuItemsLocationInWindow)
        val left = menuItemsLocationInWindow[0]
        val top = menuItemsLocationInWindow[1]
        toolsTouchableRegion.set(
            left,
            top,
            left + viewBinding.menuItems.width,
            top + viewBinding.menuItems.height,
        )
        viewBinding.root.rootSurfaceControl?.setTouchableRegion(toolsTouchableRegion)
    }
    private val updateTouchableRegionOnLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        updateTouchableRegion.run()
    }

    /**
     * Tells if this service has handled onKeyEvent with ACTION_DOWN for a key in order to return
     * the correct value when ACTION_UP is received.
     */
    private val stopPlaybackKeyHandler = StopPlaybackKeyHandler()

    override fun onCreateMenu(layoutInflater: LayoutInflater): ViewGroup {
        viewBinding = createMainOverlayMenu(
            context = context,
            debugContent = { MainLiveDebugPanel(liveDebugUiState) },
            playPauseContent = {
                AnimatedPlayPauseIcon(isDetecting)
            },
        )
        val isTutorial = viewModel.isTutorial
        viewBinding.btnSwitchScenario.isVisible = !isTutorial && isSwitchButtonInitiallyVisible
        viewBinding.btnOpenHome.isVisible = !isTutorial && isHomeButtonInitiallyVisible
        return viewBinding.root
    }

    override fun onCreate() {
        super.onCreate()

        // On supported Android versions, keep one visual window while passing Debug-area touches through it.
        viewBinding.root.addOnLayoutChangeListener(updateTouchableRegionOnLayout)
        viewBinding.root.post(updateTouchableRegion)

        // Ensure the debug view state is correct
        viewBinding.layoutDebug.visibility = View.GONE
        setOverlayViewVisibility(false)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.isStartButtonEnabled.collect(::updatePlayPauseButtonEnabledState) }
                launch { viewModel.requestedDetectionRunning.collect { requested ->
                    isDetecting = requested
                    resetAutoHideTimer()
                } }
                launch { viewModel.isSwitchButtonVisible.collect(::updateSwitchButtonVisibility) }
                launch { viewModel.isMediaProjectionStarted.collect(::updateProjectionErrorBadge) }
                launch { viewModel.toolbarDetectionState.collect(::updateDetectionState) }
                launch { viewModel.nativeLibError.collect(::showNativeLibErrorDialogIfNeeded) }
                launch { viewModel.screenCaptureError.collect(::showScreenCaptureErrorDialogIfNeeded) }
                launch {
                    viewModel.needsEntireScreenCapture.collect { needsEntireScreen ->
                        if (needsEntireScreen) {
                            Toast.makeText(context, R.string.toast_capture_requires_entire_screen, Toast.LENGTH_LONG).show()
                        }
                    }
                }
                launch { viewModel.screenshotRateLimitError.collect(::showScreenshotRateLimitErrorDialog) }
                launch { debuggingViewModel.isDebugging.collect(::updateDebugOverlayViewVisibility) }
                launch {
                    viewModel.toolbarAutoHideSettings.collect { settings ->
                        toolbarAutoHideSettings = settings
                        resetAutoHideTimer()
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()

        resetAutoHideTimer()
    }

    override fun onStop() {
        super.onStop()
        autoHideJob?.cancel()
        viewBinding.btnPlay.tag = null
    }

    override fun onDestroy() {
        warningDialogs.clear()
        viewModel.onToolbarDestroyed()
        autoHideJob?.cancel()
        viewBinding.root.removeCallbacks(updateTouchableRegion)
        viewBinding.root.removeOnLayoutChangeListener(updateTouchableRegionOnLayout)
        super.onDestroy()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        resetAutoHideTimer()
    }

    override fun onMenuTuckedChanged(isTucked: Boolean) {
        viewBinding.root.post(updateTouchableRegion)
        if (!isTucked) {
            resetAutoHideTimer()
        }
    }

    private fun resetAutoHideTimer() {
        autoHideJob?.cancel()
        if (isDetecting || isMenuTucked || !toolbarAutoHideSettings.enabled) return
        autoHideJob = lifecycleScope.launch {
            delay(toolbarAutoHideSettings.delaySeconds * 1000L)
            if (!isDetecting && !isMenuTucked && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                tuckMenu()
            }
        }
    }

    override fun onKeyEvent(keyEvent: KeyEvent): Boolean =
        stopPlaybackKeyHandler.handle(keyEvent) { viewModel.stopDetection() }

    override fun onMenuItemClicked(viewId: Int) {
        resetAutoHideTimer()
        when (viewId) {
            R.id.btn_play -> onPlayPauseClicked()
            R.id.btn_click_list -> onConfigureClicked()
            R.id.btn_switch_scenario -> onSwitchScenarioClicked()
            R.id.btn_open_home -> onOpenHomeClicked()
            R.id.btn_stop -> onStopButtonClicked()
        }
    }

    override fun shouldDebounceMenuItemClick(viewId: Int): Boolean = viewId != R.id.btn_play

    private fun onStopButtonClicked() {
        lifecycleScope.launch {
            val confirmStop = shouldConfirmStop()
            if (lifecycle.currentState != Lifecycle.State.RESUMED) return@launch
            if (!confirmStop) {
                onStopClicked()
                return@launch
            }

            context.createMacrionMessageDialog(
                title = R.string.dialog_stop_confirmation_title,
                message = R.string.dialog_stop_confirmation_message,
                confirmLabel = R.string.dialog_stop_confirmation_stop,
                cancelLabel = android.R.string.cancel,
                onConfirm = { onStopClicked() },
            ).showAsOwnedOverlay(lifecycle)
        }
    }


    private fun onConfigureClicked() {
        if (!viewModel.isScreenCaptureReady()) {
            if (viewModel.shouldRestartMediaProjection()) overlayManager.requestScreenCapture(context)
            return
        }

        viewModel.startScenarioEdition(
            isToolbarCurrent = { overlayManager.isCurrentOverlay(this) },
            onFailed = {
                Toast.makeText(
                    context,
                    io.github.vibhor1102.macrion.core.ui.R.string.toast_scenario_editor_open_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            },
            onEditionStarted = ::showScenarioConfigDialog,
        )
    }

    private fun onPlayPauseClicked() {
        // Stop is always valid while detecting; start-only prerequisites must not intercept Pause.
        if (viewModel.pauseIfRequested()) return

        if (viewModel.shouldDownloadModels()) {
            context.startActivity(AlphabetActivity.getStartIntent(context, AlphabetActivity.MODE_REQUIRED))
            return
        }

        if (!viewModel.canRequestDetection()) {
            if (viewModel.shouldRestartMediaProjection()) overlayManager.requestScreenCapture(context)
            return
        }

        if (viewModel.shouldShowStopVolumeDownTutorialDialog()) {
            showStopVolumeDownTutorialDialog()
            return
        }

        viewModel.toggleDetection()
    }

    /** Refresh the play menu item according to the scenario state. */
    private fun updatePlayPauseButtonEnabledState(canStartDetection: Boolean) =
        setMenuItemViewEnabled(viewBinding.btnPlay, canStartDetection)

    private fun updateSwitchButtonVisibility(isVisible: Boolean) {
        val effectiveVisible = !viewModel.isTutorial && isVisible
        if (!hasReceivedSwitchVisibility) {
            hasReceivedSwitchVisibility = true
            if (effectiveVisible != isSwitchButtonInitiallyVisible) return
        }
        if (viewBinding.btnSwitchScenario.isVisible == effectiveVisible) return

        if (viewBinding.btnPlay.tag == null) {
            viewBinding.btnSwitchScenario.visibility = if (effectiveVisible) View.VISIBLE else View.GONE
            return
        }

        animateLayoutChanges {
            setMenuItemVisibility(viewBinding.btnSwitchScenario, effectiveVisible)
        }
    }

    /** Refresh the menu layout according to the detection state. */
    private fun updateDetectionState(newState: UiState) {
        val currentState = viewBinding.btnPlay.tag
        if (currentState == newState) return


        viewBinding.btnPlay.tag = newState
        val isTutorial = viewModel.isTutorial
        when (newState) {
            UiState.Idle -> {
                if (currentState == null) {
                    viewBinding.btnStop.isVisible = true
                    viewBinding.btnClickList.isVisible = true
                    viewBinding.btnSwitchScenario.isVisible = !isTutorial && isSwitchButtonInitiallyVisible
                    viewBinding.btnOpenHome.isVisible = !isTutorial && isHomeButtonInitiallyVisible
                } else {
                    animateLayoutChanges {
                        setMenuItemVisibility(viewBinding.btnStop, true)
                        setMenuItemVisibility(viewBinding.btnClickList, true)
                        setMenuItemVisibility(viewBinding.btnSwitchScenario, !isTutorial && viewModel.isSwitchButtonVisible.value)
                        setMenuItemVisibility(viewBinding.btnOpenHome, !isTutorial && isHomeButtonInitiallyVisible)
                    }
                }
                resetAutoHideTimer()
            }

            UiState.Detecting -> {
                if (isMenuTucked) {
                    untuckMenu()
                }
                autoHideJob?.cancel()
                if (currentState == null) {
                    viewBinding.btnStop.isVisible = false
                    viewBinding.btnClickList.isVisible = false
                    viewBinding.btnSwitchScenario.isVisible = false
                    viewBinding.btnOpenHome.isVisible = false
                } else {
                    animateLayoutChanges {
                        setMenuItemVisibility(viewBinding.btnStop, false)
                        setMenuItemVisibility(viewBinding.btnClickList, false)
                        setMenuItemVisibility(viewBinding.btnSwitchScenario, false)
                        setMenuItemVisibility(viewBinding.btnOpenHome, false)
                    }
                }
            }
        }
    }

    private fun updateProjectionErrorBadge(isProjectionStarted: Boolean) {
        viewBinding.errorBadge.visibility = if (isProjectionStarted) View.GONE else View.VISIBLE
    }

    /**
     * Change the debug state of this UI.
     * @param isVisible true when the debug view should be shown, false to hide it.
     */
    private fun updateDebugOverlayViewVisibility(isVisible: Boolean) {
        val effectiveVisible = !viewModel.isTutorial && isVisible
        if (effectiveVisible && debugObservableJob == null) {
            viewBinding.layoutDebug.visibility = View.VISIBLE
            debugObservableJob = observeDebugValues()

        } else if (!effectiveVisible && debugObservableJob != null) {
            debugObservableJob?.cancel()
            debugObservableJob = null

            updateLiveDebugUiState(null)
            viewBinding.layoutDebug.visibility = View.GONE
        } else if (!effectiveVisible) {
            viewBinding.layoutDebug.visibility = View.GONE
        }
    }

    /**
     * Observe the values for the debug and update the debug views.
     * @return the coroutine job for the observable. Can be cancelled to stop the observation.
     */
    private fun observeDebugValues() = lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch {
                debuggingViewModel.debugLastPositive.collect(::updateLiveDebugUiState)
            }
        }
    }

    private fun updateLiveDebugUiState(uiState: LiveDebuggingUiState?) {
        liveDebugUiState = uiState
    }

    private fun showScenarioConfigDialog() =
        overlayManager.navigateTo(
            context = context,
            newOverlay = ScenarioDialog(
                onConfigDiscarded = viewModel::cancelScenarioChanges,
                onConfigSaved = { viewModel.saveScenarioChanges { success -> if (!success) showScenarioSaveErrorDialog() } },
            ),
            hideCurrent = true,
        )

    private fun showScenarioSaveErrorDialog() {
        lifecycleScope.launch {
            awaitCurrentOverlay()
            val errorDialog = context.createMacrionMessageDialog(
                title = R.string.dialog_overlay_title_warning,
                message = io.github.vibhor1102.macrion.core.ui.R.string.error_dialog_message_scenario_saving,
                confirmLabel = R.string.generic_modify,
                cancelLabel = android.R.string.cancel,
                onConfirm = { if (overlayManager.isCurrentOverlay(this@MainMenu)) showScenarioConfigDialog() },
                onCancel = { if (overlayManager.isCurrentOverlay(this@MainMenu)) viewModel.cancelScenarioChanges() },
            )
            errorDialog.showAsOwnedOverlay(lifecycle, onShowFailed = {
                if (overlayManager.isCurrentOverlay(this@MainMenu)) showScenarioConfigDialog()
            })
        }
    }

    private fun showStopVolumeDownTutorialDialog() {
        tutorialNavigator.showTipDialog(context, lifecycle, Tip.STOP_WITH_VOLUME_DOWN) {
            if (overlayManager.isCurrentOverlay(this) && !viewModel.requestedDetectionRunning.value) {
                viewModel.toggleDetection()
            }
        }
    }

    private fun showNativeLibErrorDialogIfNeeded(haveError: Boolean) =
        showDetectionWarning(R.string.error_dialog_message_error_native_lib, haveError)

    private fun showScreenCaptureErrorDialogIfNeeded(haveError: Boolean) =
        showDetectionWarning(R.string.error_dialog_message_screen_capture_unsupported, haveError)

    private fun showDetectionWarning(message: Int, visible: Boolean) {
        if (!visible) {
            warningDialogs.remove(message)?.dismiss()
            return
        }

        showWarningOnce(message) {
            context.createMacrionMessageDialog(
                title = R.string.dialog_overlay_title_warning,
                message = message,
                onConfirm = {
                    if (message in warningDialogs && overlayManager.isCurrentOverlay(this)) onStopClicked()
                },
            )
        }
    }

    private fun showScreenshotRateLimitErrorDialog(limit: Int) {
        showWarningOnce(R.string.dialog_screenshot_rate_limit_title) {
            context.createMacrionMessageDialog(
                title = context.getString(R.string.dialog_screenshot_rate_limit_title),
                message = context.resources.getQuantityString(
                    R.plurals.dialog_screenshot_rate_limit_message,
                    limit,
                    limit,
                ),
                onConfirm = {},
            )
        }
    }

    private fun showWarningOnce(id: Int, create: () -> Dialog) {
        if (id in warningDialogs || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return

        val dialog = create()
        warningDialogs[id] = dialog
        val forgetDialog: () -> Unit = { warningDialogs.remove(id, dialog) }
        dialog.showAsOwnedOverlay(lifecycle, onShowFailed = forgetDialog, onDismissed = forgetDialog)
    }
}
