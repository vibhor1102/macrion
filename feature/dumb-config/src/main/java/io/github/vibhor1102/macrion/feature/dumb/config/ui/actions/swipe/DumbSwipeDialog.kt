/*
 * Copyright (C) 2023 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.swipe

import android.graphics.Point
import android.graphics.PointF
import android.view.ViewGroup
import androidx.compose.runtime.*
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.graphics.toPoint
import androidx.core.graphics.toPointF
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.core.common.overlays.base.viewModels
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.PositionSelectorMenu
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.ui.compose.toOptionalTouchDelayMs
import io.github.vibhor1102.macrion.core.ui.compose.MacrionGestureEditor
import io.github.vibhor1102.macrion.core.ui.compose.ExistingActionPicker
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription
import io.github.vibhor1102.macrion.feature.dumb.config.R
import io.github.vibhor1102.macrion.feature.dumb.config.di.DumbConfigViewModelsEntryPoint
import io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.DumbCombinationOptions
import io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.DumbActionHeaderMenu
import io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.toPickerOptions
import io.github.vibhor1102.macrion.core.ui.R as UiR

class DumbSwipeDialog(
    private val dumbSwipe: DumbAction.DumbSwipe,
    private val onConfirmClicked: (DumbAction.DumbSwipe) -> Unit,
    private val onDeleteClicked: (DumbAction.DumbSwipe) -> Unit,
    private val onDismissClicked: () -> Unit,
    private val isCombinedChild: Boolean = false,
    private val canDelete: Boolean = true,
    private val combinationOptions: DumbCombinationOptions? = null,
) : OverlayDialog(UiR.style.AppTheme) {
    private var showingExistingPicker by mutableStateOf(false)
    private val viewModel: DumbSwipeViewModel by viewModels(
        entryPoint = DumbConfigViewModelsEntryPoint::class.java,
        creator = { dumbSwipeViewModel() },
    )

    override fun onCreateView(): ViewGroup {
        viewModel.initializeDraft(dumbSwipe)
        return ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { MacrionTheme { this@DumbSwipeDialog.Content() } }
        }
    }

@Composable private fun Content() {
        if (showingExistingPicker) {
            ExistingActionPicker(combinationOptions?.existingActions.orEmpty().toPickerOptions(),
                onBack = { showingExistingPicker = false }) { other ->
                val source = viewModel.getEditedDumbSwipe() ?: return@ExistingActionPicker
                combinationOptions?.onExisting?.invoke(source, other)
            }
            return
        }
        val initialName by viewModel.name.collectAsStateWithLifecycle(initialValue = null)
        val initialDuration by viewModel.swipeDuration.collectAsStateWithLifecycle(initialValue = null)
        val initialCount by viewModel.repeatCount.collectAsStateWithLifecycle(initialValue = null)
        val initialDelay by viewModel.repeatDelay.collectAsStateWithLifecycle(initialValue = null)
        val initialWaitBefore by viewModel.waitBefore.collectAsStateWithLifecycle(initialValue = null)
        val initialWaitAfter by viewModel.waitAfter.collectAsStateWithLifecycle(initialValue = null)
        var name by remember { mutableStateOf("") }
        var duration by remember { mutableStateOf("") }
        var count by remember { mutableStateOf("") }
        var delay by remember { mutableStateOf("") }
        var waitBefore by remember { mutableStateOf("") }
        var waitAfter by remember { mutableStateOf("") }
        LaunchedEffect(initialName) { initialName?.let { name = it } }
        LaunchedEffect(initialDuration) { initialDuration?.let { duration = it } }
        LaunchedEffect(initialCount) { initialCount?.let { count = it } }
        LaunchedEffect(initialDelay) { initialDelay?.let { delay = it } }
        LaunchedEffect(initialWaitBefore) { initialWaitBefore?.let { waitBefore = it } }
        LaunchedEffect(initialWaitAfter) { initialWaitAfter?.let { waitAfter = it } }
        MacrionGestureEditor(
            headerActions = combinationOptions?.let { options ->
                { DumbActionHeaderMenu(
                    showNewOptions = true,
                    canAdd = true,
                    canCombineExisting = options.existingActions.isNotEmpty(),
                    onNewClick = { viewModel.getEditedDumbSwipe()?.let(options.onNewClick) },
                    onNewSwipe = { viewModel.getEditedDumbSwipe()?.let(options.onNewSwipe) },
                    onExisting = { showingExistingPicker = true },
                ) }
            },
            deleteEnabled = canDelete,
            title = context.getString(R.string.item_title_dumb_swipe), name = name, duration = duration,
            repeatCount = count, repeatDelay = delay,
            showRepetition = !isCombinedChild,
            positionTitle = context.getString(UiR.string.field_swipe_positions_title),
            positionDescription = viewModel.swipePositionText.collectAsStateWithLifecycle("").value,
            nameLabel = context.getString(UiR.string.input_field_label_name),
            durationLabel = context.getString(UiR.string.input_field_label_swipe_duration),
            repeatCountLabel = context.getString(R.string.input_field_label_repeat_count),
            repeatDelayLabel = context.getString(R.string.input_field_label_repeat_delay),
            nameError = viewModel.nameError.collectAsStateWithLifecycle(false).value,
            durationError = viewModel.swipeDurationError.collectAsStateWithLifecycle(false).value,
            repeatCountError = viewModel.repeatCountError.collectAsStateWithLifecycle(false).value,
            repeatDelayError = viewModel.repeatDelayError.collectAsStateWithLifecycle(false).value,
            infiniteRepeat = viewModel.repeatInfiniteState.collectAsStateWithLifecycle(false).value,
            saveEnabled = viewModel.isValidDumbSwipe.collectAsStateWithLifecycle(false).value,
            maxNameLength = context.resources.getInteger(UiR.integer.name_max_length),
            infiniteRepeatIcon = R.drawable.ic_infinite,
            waitBefore = waitBefore,
            waitAfter = waitAfter,
            onNameChanged = { name = it; viewModel.setName(it) },
            onDurationChanged = { duration = it; viewModel.setPressDurationMs(it.toLongOrNull() ?: 0) },
            onRepeatCountChanged = { count = it; viewModel.setRepeatCount(it.toIntOrNull() ?: 0) },
            onRepeatDelayChanged = { delay = it; viewModel.setRepeatDelay(it.toLongOrNull() ?: 0) },
            onInfiniteRepeatChanged = viewModel::toggleInfiniteRepeat,
            onWaitBeforeChanged = { waitBefore = it; viewModel.setWaitBeforeMs(it.toOptionalTouchDelayMs()) },
            onWaitAfterChanged = { waitAfter = it; viewModel.setWaitAfterMs(it.toOptionalTouchDelayMs()) },
            onPositionClicked = ::onPositionCardClicked,
            onDismiss = { onDismissClicked(); back() },
            onDelete = { viewModel.getEditedDumbSwipe()?.let(onDeleteClicked); back() },
            onSave = { viewModel.getEditedDumbSwipe()?.let { viewModel.saveLastConfig(context); onConfirmClicked(it); back() } },
        )
    }

    private fun onPositionCardClicked() {
        viewModel.getEditedDumbSwipe()?.let { swipe ->
            overlayManager.navigateTo(context, PositionSelectorMenu(
                itemBriefDescription = SwipeDescription(
                    swipeDurationMs = swipe.swipeDurationMs,
                    from = swipe.fromPosition.toEditionPosition(),
                    to = swipe.toPosition.toEditionPosition(),
                    path = swipe.path,
                ),
                onConfirm = { description -> (description as? SwipeDescription)?.let {
                    viewModel.setPositions(it.from?.toPoint(), it.to?.toPoint(), it.path)
                } },
            ), hideCurrent = true)
        }
    }

    override fun back() {
        if (showingExistingPicker) showingExistingPicker = false else super.back()
    }

    private fun Point.toEditionPosition(): PointF? = if (x < 0 || y < 0) null else toPointF()
}
