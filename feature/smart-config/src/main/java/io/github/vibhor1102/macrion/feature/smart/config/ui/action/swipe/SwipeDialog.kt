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
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.swipe

import io.github.vibhor1102.macrion.feature.smart.config.ui.action.PositionCountersEditor

import android.util.Log
import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.graphics.toPoint
import androidx.core.graphics.toPointF
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import android.app.Dialog
import io.github.vibhor1102.macrion.core.common.overlays.base.viewModels
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.PositionSelectorMenu
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredOverlayType
import io.github.vibhor1102.macrion.core.ui.compose.toOptionalTouchDelayMs
import io.github.vibhor1102.macrion.core.ui.compose.MacrionPositionGestureEditor
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.di.ScenarioConfigViewModelsEntryPoint
import io.github.vibhor1102.macrion.feature.smart.config.ui.action.OnActionConfigCompleteListener
import io.github.vibhor1102.macrion.feature.smart.config.ui.action.brief.SmartActionHeaderMenu
import io.github.vibhor1102.macrion.feature.smart.config.ui.action.brief.toPickerOptions
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.dialogs.showCloseWithoutSavingDialog
import kotlinx.coroutines.launch
import io.github.vibhor1102.macrion.core.ui.R as UiR

class SwipeDialog(
    private val listener: OnActionConfigCompleteListener,
    private val canDelete: Boolean = true,
    private val combinationOptions: io.github.vibhor1102.macrion.feature.smart.config.ui.action.brief.SmartCombinationOptions? = null,
) : OverlayDialog(R.style.ScenarioConfigTheme) {

    private var showingExistingPicker by androidx.compose.runtime.mutableStateOf(false)

    override fun tutorialMonitoringTag(): String = MonitoredOverlayType.SWIPE.name

    private val viewModel: SwipeViewModel by viewModels(
        entryPoint = ScenarioConfigViewModelsEntryPoint::class.java,
        creator = { swipeViewModel() },
    )

    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MacrionTheme { this@SwipeDialog.Content() } }
    }

    override fun onDialogCreated(dialog: Dialog) {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.isEditingAction.collect(::onActionEditingStateChanged)
            }
        }
    }

    @Composable
    private fun Content() {
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        val ui = state ?: return
        if (showingExistingPicker) {
            io.github.vibhor1102.macrion.core.ui.compose.ExistingActionPicker(
                options = combinationOptions?.existingActions.orEmpty().toPickerOptions(context),
                onBack = { showingExistingPicker = false },
                onSelected = { other ->
                    val source = viewModel.getEditedSwipe() ?: return@ExistingActionPicker
                    showingExistingPicker = false
                    combinationOptions?.onExisting?.invoke(source, other)
                },
            )
            return
        }
        MacrionPositionGestureEditor(
            deleteEnabled = canDelete,
            title = context.getString(R.string.dialog_title_swipe),
            name = ui.name.orEmpty(),
            duration = ui.swipeDuration.orEmpty(),
            positionTitle = context.getString(R.string.field_swipe_positions_title),
            positionDescription = ui.positionsDescription,
            nameLabel = context.getString(R.string.generic_name),
            durationLabel = context.getString(UiR.string.input_field_label_swipe_duration),
            nameError = ui.nameError,
            durationError = ui.swipeDurationError,
            positionError = ui.positionsError,
            saveEnabled = ui.canBeSaved,
            maxNameLength = context.resources.getInteger(UiR.integer.name_max_length),
            waitBefore = ui.waitBeforeMs.orEmpty(),
            waitAfter = ui.waitAfterMs.orEmpty(),
            onNameChanged = viewModel::setName,
            onDurationChanged = { viewModel.setSwipeDuration(it.toLongOrNull()) },
            onPositionClicked = ::showPositionSelector,
            onWaitBeforeChanged = { viewModel.setWaitBeforeMs(it.toOptionalTouchDelayMs()) },
            onWaitAfterChanged = { viewModel.setWaitAfterMs(it.toOptionalTouchDelayMs()) },
            onDismiss = ::back,
            onDelete = ::onDeleteButtonClicked,
            onSave = ::onSaveButtonClicked,
            positionOptions = {
                val swipe = ui.configuredAction
                PositionCountersEditor(
                    context.getString(R.string.coordinate_start_counters_title), swipe.fromCounters, swipe.from,
                    viewModel.counterNames, { viewModel.setPositionCounters(true, it) }, enabled = swipe.path?.isCurved != true,
                )
                PositionCountersEditor(
                    context.getString(R.string.coordinate_end_counters_title), swipe.toCounters, swipe.to,
                    viewModel.counterNames, { viewModel.setPositionCounters(false, it) }, enabled = swipe.path?.isCurved != true,
                )
                if (swipe.path?.isCurved == true) androidx.compose.material3.Text(context.getString(R.string.coordinate_curve_hint))
            },
            headerActions = combinationOptions?.let { options ->
                {
                    SmartActionHeaderMenu(
                        showNewOptions = true,
                        canAdd = true,
                        canCombineExisting = options.existingActions.isNotEmpty(),
                        onNewClick = { viewModel.getEditedSwipe()?.let(options.onNewClick) },
                        onNewSwipe = { viewModel.getEditedSwipe()?.let(options.onNewSwipe) },
                        onExisting = { showingExistingPicker = true },
                    )
                }
            },
        )
    }

    override fun back() {
        if (showingExistingPicker) { showingExistingPicker = false; return }
        if (viewModel.hasUnsavedModifications()) {
            showCloseWithoutSavingDialog {
                listener.onDismissClicked()
                super.back()
            }
            return
        }
        listener.onDismissClicked()
        super.back()
    }

    private fun onSaveButtonClicked() {
        viewModel.saveLastConfig()
        listener.onConfirmClicked()
        super.back()
    }

    private fun onDeleteButtonClicked() {
        listener.onDeleteClicked()
        super.back()
    }

    private fun showPositionSelector() {
        viewModel.getEditedSwipe()?.let { swipe ->
            overlayManager.navigateTo(
                context = context,
                newOverlay = PositionSelectorMenu(
                    tutorialMonitoringTag = MonitoredOverlayType.SWIPE_POSITION.name,
                    itemBriefDescription = SwipeDescription(
                        from = swipe.from?.toPointF(),
                        to = swipe.to?.toPointF(),
                        swipeDurationMs = swipe.swipeDuration ?: 250L,
                        path = swipe.path,
                    ),
                    onConfirm = { description ->
                        (description as SwipeDescription).let {
                            viewModel.setPositions(it.from!!.toPoint(), it.to!!.toPoint(), it.path)
                        }
                    },
                ),
                hideCurrent = true,
            )
        }
    }

    private fun onActionEditingStateChanged(isEditingAction: Boolean) {
        if (!isEditingAction) {
            Log.e(TAG, "Closing SwipeDialog because there is no action edited")
            finish()
        }
    }
}

private const val TAG = "SwipeDialog"
