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
package io.github.vibhor1102.macrion.feature.dumb.config.ui.actions

import android.content.Context
import android.graphics.Point
import android.util.Log

import androidx.core.graphics.toPoint

import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.MultiChoiceDialog
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.PositionSelectorMenu
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription
import io.github.vibhor1102.macrion.feature.dumb.config.R
import io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.click.DumbClickDialog
import io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.copy.DumbActionCopyDialog
import io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.pause.DumbPauseDialog
import io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.split.DumbSplitActionDialog
import io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.swipe.DumbSwipeDialog
import io.github.vibhor1102.macrion.core.ui.R as UiR

internal fun OverlayManager.startDumbActionCreationUiFlow(
    context: Context,
    creator: DumbActionCreator,
    listener: DumbActionUiFlowListener,
) {
    if (!listener.isDraftOpen()) return
    Log.d(TAG, "Starting dumb action creation ui flow")

    navigateTo(
        context = context,
        newOverlay = MultiChoiceDialog(
            theme = UiR.style.AppTheme,
            dialogTitleText = R.string.dialog_overlay_title_dumb_action_type,
            choices = allDumbActionChoices(),
            onChoiceSelected = { choice ->
                if (!listener.isDraftOpen()) return@MultiChoiceDialog
                when (choice) {
                    DumbActionTypeChoice.Copy -> onCopyDumbActionSelected(context, creator, listener)
                    DumbActionTypeChoice.Click -> onDumbClickCreationSelected(context, creator, listener)
                    DumbActionTypeChoice.Swipe -> onDumbSwipeCreationSelected(context, creator, listener)
                    DumbActionTypeChoice.Zoom -> startDumbSplitActionEditionUiFlow(
                        context,
                        creator.createNewDumbZoomInOut(),
                        listener,
                    )
                    DumbActionTypeChoice.Pause -> startDumbPauseEditionFlow(
                        context,
                        creator.createNewDumbPause(),
                        listener
                    )
                }
            },
            onCanceled = listener.onDumbActionCreationCancelled,
        )
    )
}

internal fun OverlayManager.startDumbActionEditionUiFlow(
    context: Context,
    dumbAction: DumbAction,
    listener: DumbActionUiFlowListener,
) {
    if (!listener.isDraftOpen()) return
    Log.d(TAG, "Starting dumb action edition ui flow")

    when (dumbAction) {
        is DumbAction.DumbClick -> startDumbClickEditionUiFlow(context, dumbAction, listener)
        is DumbAction.DumbSwipe -> startDumbSwipeEditionFlow(context, dumbAction, listener)
        is DumbAction.DumbPause -> startDumbPauseEditionFlow(context, dumbAction, listener)
        is DumbAction.DumbSplitAction -> startDumbSplitActionEditionUiFlow(context, dumbAction, listener)
    }
}

internal fun OverlayManager.startDumbSplitActionEditionUiFlow(
    context: Context,
    dumbSplitAction: DumbAction.DumbSplitAction,
    listener: DumbActionUiFlowListener,
) {
    if (!listener.isDraftOpen()) return
    Log.d(TAG, "Starting dumb split action edition ui flow: $dumbSplitAction")

    navigateTo(
        context = context,
        newOverlay = DumbSplitActionDialog(
            dumbSplitAction = dumbSplitAction,
            onConfirmClicked = listener.onDumbActionSaved,
            onDeleteClicked = listener.onDumbActionDeleted,
            onDismissClicked = listener.onDumbActionCreationCancelled,
            onUnsplitClicked = listener.onDumbActionUnsplit,
            combinationOptions = listener.combinationOptionsFor?.invoke(dumbSplitAction),
            closeSourceEditorOnSave = listener.closeSourceEditorOnSave,
        ),
        hideCurrent = true,
    )
}

private fun OverlayManager.startDumbClickEditionUiFlow(
    context: Context,
    dumbClick: DumbAction.DumbClick,
    listener: DumbActionUiFlowListener,
) {
    if (!dumbClick.isValid()) {
        Log.e(TAG, "Can't start dumb click edition ui flow, click is invalid: $dumbClick")
        listener.onDumbActionCreationCancelled()
        return
    }
    Log.d(TAG, "Starting dumb click edition ui flow: $dumbClick")

    navigateTo(
        context = context,
        newOverlay = DumbClickDialog(
            dumbClick = dumbClick,
            onConfirmClicked = listener.onDumbActionSaved,
            onDeleteClicked = listener.onDumbActionDeleted,
            onDismissClicked = listener.onDumbActionCreationCancelled,
            combinationOptions = listener.combinationOptionsFor?.invoke(dumbClick),
        ),
        hideCurrent = true,
    )
}

internal fun OverlayManager.onCopyDumbActionSelected(
    context: Context,
    creator: DumbActionCreator,
    listener: DumbActionUiFlowListener,
) {
    if (!listener.isDraftOpen()) return
    Log.d(TAG, "Starting dumb action copy ui flow")

    navigateTo(
        context = context,
        newOverlay = DumbActionCopyDialog(
            onActionSelected = { actionToCopy ->
                if (!listener.isDraftOpen()) return@DumbActionCopyDialog
                startDumbActionEditionUiFlow(
                    context = context,
                    dumbAction = creator.createDumbActionCopy(actionToCopy),
                    listener = listener,
                )
            }
        )
    )
}

private fun OverlayManager.onDumbClickCreationSelected(
    context: Context,
    creator: DumbActionCreator,
    listener: DumbActionUiFlowListener,
) {
    Log.d(TAG, "Dumb click creation selected, opening position selection menu")

    navigateTo(
        context = context,
        newOverlay = PositionSelectorMenu(
            itemBriefDescription = ClickDescription(),
            onConfirm = { description ->
                if (!listener.isDraftOpen()) return@PositionSelectorMenu
                (description as? ClickDescription)?.position?.let { position ->
                    startDumbClickEditionUiFlow(
                        context = context,
                        dumbClick = creator.createNewDumbClick(position.toPoint()),
                        listener = listener,
                    )
                } ?: listener.onDumbActionCreationCancelled()
            },
            onDismiss = listener.onDumbActionCreationCancelled,
        ),
        hideCurrent = true,
    )
}

private fun OverlayManager.startDumbSwipeEditionFlow(
    context: Context,
    dumbSwipe: DumbAction.DumbSwipe,
    listener: DumbActionUiFlowListener,
) {
    if (!dumbSwipe.isValid()) {
        Log.e(TAG, "Can't start dumb swipe edition ui flow, swipe is invalid: $dumbSwipe")
        listener.onDumbActionCreationCancelled()
        return
    }
    Log.d(TAG, "Starting dumb swipe edition ui flow: $dumbSwipe")

    navigateTo(
        context = context,
        newOverlay = DumbSwipeDialog(
            dumbSwipe = dumbSwipe,
            onConfirmClicked = listener.onDumbActionSaved,
            onDeleteClicked = listener.onDumbActionDeleted,
            onDismissClicked = listener.onDumbActionCreationCancelled,
            combinationOptions = listener.combinationOptionsFor?.invoke(dumbSwipe),
        ),
        hideCurrent = true,
    )
}

private fun OverlayManager.onDumbSwipeCreationSelected(
    context: Context,
    creator: DumbActionCreator,
    listener: DumbActionUiFlowListener,
) {
    Log.d(TAG, "Dumb swipe creation selected, opening position selection menu")

    navigateTo(
        context = context,
        newOverlay = PositionSelectorMenu(
            itemBriefDescription = SwipeDescription(),
            useRecordedSwipeDuration = true,
            onConfirm = { description ->
                if (!listener.isDraftOpen()) return@PositionSelectorMenu
                (description as? SwipeDescription)?.let { swipeDesc ->
                    val from = swipeDesc.from
                    val to = swipeDesc.to
                    if (from == null || to == null) {
                        listener.onDumbActionCreationCancelled()
                        return@let
                    }

                    startDumbSwipeEditionFlow(
                        context = context,
                        dumbSwipe = creator.createNewDumbSwipe(
                            from.toPoint(),
                            to.toPoint(),
                        ).copy(path = swipeDesc.path, swipeDurationMs = swipeDesc.swipeDurationMs),
                        listener = listener,
                    )
                } ?: listener.onDumbActionCreationCancelled()
            },
            onDismiss = listener.onDumbActionCreationCancelled,
        ),
        hideCurrent = true,
    )
}

private fun OverlayManager.startDumbPauseEditionFlow(
    context: Context,
    dumbPause: DumbAction.DumbPause,
    listener: DumbActionUiFlowListener,
) {
    Log.d(TAG, "Dumb pause creation selected: $dumbPause")

    navigateTo(
        context = context,
        newOverlay = DumbPauseDialog(
            dumbPause = dumbPause,
            onConfirmClicked = listener.onDumbActionSaved,
            onDeleteClicked = listener.onDumbActionDeleted,
            onDismissClicked = listener.onDumbActionCreationCancelled,
        ),
        hideCurrent = true,
    )
}



internal class DumbActionUiFlowListener(
    val isDraftOpen: () -> Boolean,
    onDumbActionSaved: (dumbAction: DumbAction) -> Unit,
    onDumbActionDeleted: (dumbAction: DumbAction) -> Unit,
    val onDumbActionCreationCancelled: () -> Unit,
    onDumbActionUnsplit: ((DumbAction.DumbSplitAction) -> Unit)? = null,
    val combinationOptionsFor: ((DumbAction) -> DumbCombinationOptions?)? = null,
    val closeSourceEditorOnSave: Boolean = false,
) {
    val onDumbActionSaved = whileDraftIsOpen(onDumbActionSaved)
    val onDumbActionDeleted = whileDraftIsOpen(onDumbActionDeleted)
    val onDumbActionUnsplit = onDumbActionUnsplit?.let { whileDraftIsOpen(it) }

    private fun <T : DumbAction> whileDraftIsOpen(callback: (T) -> Unit): (T) -> Unit = { action ->
        if (isDraftOpen()) callback(action)
    }
}

internal class DumbActionCreator(
    val createNewDumbClick: (position: Point) -> DumbAction.DumbClick,
    val createNewDumbSwipe: (from: Point, to: Point) -> DumbAction.DumbSwipe,
    val createNewDumbPause: () -> DumbAction.DumbPause,
    val createNewDumbZoomInOut: () -> DumbAction.DumbSplitAction,
    val createDumbActionCopy: (DumbAction) -> DumbAction,
)


private const val TAG = "DumbActionUiFlow"
