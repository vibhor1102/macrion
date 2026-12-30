/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.image

import io.github.vibhor1102.macrion.core.common.overlays.menu.ComposeOverlayMenuHost
import io.github.vibhor1102.macrion.core.common.overlays.menu.findOverlayView

import android.util.Log
import android.view.View
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenuButtonView
import android.widget.Toast

import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import io.github.vibhor1102.macrion.core.common.tutorial.navigation.getTutorialNavigator

import io.github.vibhor1102.macrion.core.common.overlays.base.viewModels
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenu
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.Tip
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.starters.requestScreenCapture
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.data.ScenarioEditor
import io.github.vibhor1102.macrion.feature.smart.config.ui.createValidationOverlayToolbar
import io.github.vibhor1102.macrion.feature.smart.config.di.ScenarioConfigViewModelsEntryPoint
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredOverlayType
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.selector.SelectorController
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.selector.SelectorOverlay
import io.github.vibhor1102.macrion.core.common.overlays.R as OverlaysR
import io.github.vibhor1102.macrion.core.ui.R as UiR

/**
 * [OverlayMenu] implementation for displaying the area selection menu and the area to be captured in order
 * to create a new event condition.
 *
 * @param draft the event draft that opened this menu.
 * @param onConditionSelected listener upon confirmation of the area to be capture to create the event condition.
 */
internal class CaptureMenu(
    private val draft: ScenarioEditor.EventDraft,
    private val onConditionSelected: (ScreenCondition.Image) -> Unit
) : OverlayMenu(theme = R.style.ScenarioConfigTheme) {

    override fun tutorialMonitoringTag(): String = MonitoredOverlayType.CAPTURE_MENU.name

    private companion object {

        /** Tag for logs */
        private const val TAG = "ConditionSelectorMenu"
    }

    private enum class CaptureStep {
        TAKE_SCREENSHOT, CAPTURING, ADJUST_SELECTION, SAVING
    }

    /** The view model for this menu. */
    private val viewModel: CaptureViewModel by viewModels(
        entryPoint = ScenarioConfigViewModelsEntryPoint::class.java,
        creator = { captureViewModel() },
    )

    private lateinit var menuView: ComposeOverlayMenuHost
    private val confirmButton get() = menuView.findOverlayView<OverlayMenuButtonView>(R.id.btn_confirm)
    private val cancelButton get() = menuView.findOverlayView<OverlayMenuButtonView>(R.id.btn_cancel)
    private val helpButton get() = menuView.findOverlayView<OverlayMenuButtonView>(R.id.btn_help)
    private val hideButton get() = menuView.findOverlayView<OverlayMenuButtonView>(OverlaysR.id.btn_hide_overlay)
    /** Compose selector state retained across the menu and overlay view lifecycles. */
    private val selectorController = SelectorController(hasCapture = true, ::onSelectorValidityChanged)

    /** The current state of the overlay. */
    private var state = CaptureStep.TAKE_SCREENSHOT
        set(value) {
            field = value
            when (value) {
                CaptureStep.TAKE_SCREENSHOT -> {
                    confirmButton.setImageResource(UiR.drawable.ic_capture)
                    setMenuVisibility(View.VISIBLE)
                    setMenuItemsVisibility(
                        mapOf(
                            helpButton to false,
                            hideButton to false,
                        )
                    )
                    setOverlayViewVisibility(false)
                    selectorController.setShown(false)
                    setMenuItemViewEnabled(confirmButton, true)
                    setMenuItemViewEnabled(cancelButton, true)
                }
                CaptureStep.CAPTURING -> {
                    setMenuVisibility(View.GONE)
                    setOverlayViewVisibility(true)
                    selectorController.setShown(false)
                }
                CaptureStep.ADJUST_SELECTION -> {
                    confirmButton.setImageResource(UiR.drawable.ic_confirm)
                    setMenuVisibility(View.VISIBLE)
                    setMenuItemsVisibility(
                        mapOf(
                            helpButton to true,
                            hideButton to true,
                        )
                    )
                    selectorController.setShown(true)
                    setMenuItemViewEnabled(confirmButton, selectorController.isValid)
                    setMenuItemViewEnabled(cancelButton, true)
                    setMenuItemViewEnabled(helpButton, true)
                    setMenuItemViewEnabled(hideButton, true)
                }
                CaptureStep.SAVING -> {
                    setMenuItemViewEnabled(confirmButton, false)
                    setMenuItemViewEnabled(cancelButton, false)
                    setMenuItemViewEnabled(helpButton, false)
                    setMenuItemViewEnabled(hideButton, false)
                    selectorController.setShown(true)
                }
            }
        }

    override fun animateOverlayView(): Boolean = false

    override fun onCreateMenu(): ComposeOverlayMenuHost {
        menuView = createValidationOverlayToolbar(context)
        return menuView
    }

    override fun onCreateOverlayView(): View = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MacrionTheme { SelectorOverlay(selectorController) } }
    }

    override fun onStart() {
        super.onStart()
        state = CaptureStep.TAKE_SCREENSHOT
    }

    override fun onStop() = viewModel.cancelCapture()

    override fun onMenuItemClicked(viewId: Int) {
        when (viewId) {
            R.id.btn_confirm -> onConfirm()
            R.id.btn_cancel -> onCancel()
            R.id.btn_help -> onHelp()
        }
    }

    /**
     * Called when the validity of the selector have changed.
     * Update the buttons to avoid a capture if the selector can't provide the bitmap.
     *
     * @param isValid validity of the selector.
     */
    private fun onSelectorValidityChanged(isValid: Boolean) {
        if (state == CaptureStep.ADJUST_SELECTION) setMenuItemViewEnabled(confirmButton, isValid)
    }

    /**
     * Called when the user press the confirmation button.
     * Depending on the current [state], this will have different effect.
     */
    private fun onConfirm() {
        when (state) {
            CaptureStep.TAKE_SCREENSHOT -> onTakeScreenshotClicked()

            CaptureStep.ADJUST_SELECTION -> {
                state = CaptureStep.SAVING
                try {
                    val selection = selectorController.getCaptureSelection()
                    viewModel.createImageCondition(draft, context, selection) { imageCondition ->
                        if (imageCondition == null) {
                            state = CaptureStep.ADJUST_SELECTION
                            Toast.makeText(context, R.string.toast_condition_image_save_failed, Toast.LENGTH_SHORT).show()
                        } else {
                            back()
                            onConditionSelected(imageCondition)
                        }
                    }
                } catch (ex: IllegalStateException) {
                    Log.e(TAG, "Condition selection failed", ex)
                    state = CaptureStep.ADJUST_SELECTION
                }
            }

            CaptureStep.CAPTURING, CaptureStep.SAVING -> Unit
        }
    }

    /**
     * Called when the user press the cancel button.
     * Depending on the current state, dismiss this overlay or return to the previous step.
     */
    private fun onCancel() {
        when (state) {
            CaptureStep.TAKE_SCREENSHOT -> back()
            CaptureStep.ADJUST_SELECTION -> state = CaptureStep.TAKE_SCREENSHOT
            CaptureStep.CAPTURING, CaptureStep.SAVING -> Unit
        }
    }

    private fun onHelp() {
        context.getTutorialNavigator().showTipDialog(
            context = context,
            lifecycle = lifecycle,
            tip = Tip.IMAGE_CAPTURE,
        )
    }

    private fun onTakeScreenshotClicked() {
        if (viewModel.needsScreenCapture()) {
            overlayManager.requestScreenCapture(context)
            return
        }
        state = CaptureStep.CAPTURING
        viewModel.takeScreenshot { screenshot ->
            if (screenshot == null) {
                Toast.makeText(context, R.string.toast_capture_failed, Toast.LENGTH_LONG).show()
                state = CaptureStep.TAKE_SCREENSHOT
                return@takeScreenshot
            }

            selectorController.showCapture(screenshot)
            state = CaptureStep.ADJUST_SELECTION
        }
    }
}
