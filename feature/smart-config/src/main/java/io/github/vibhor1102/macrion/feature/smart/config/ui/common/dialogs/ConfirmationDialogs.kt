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
package io.github.vibhor1102.macrion.feature.smart.config.ui.common.dialogs

import androidx.annotation.StringRes
import io.github.vibhor1102.macrion.core.common.overlays.base.BaseOverlay
import io.github.vibhor1102.macrion.core.common.overlays.dialog.showAsOwnedOverlay
import io.github.vibhor1102.macrion.core.ui.compose.createMacrionMessageDialog

import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.core.ui.R as UiR



internal fun BaseOverlay.showCloseWithoutSavingDialog(onOkPressed: () -> Unit): Unit =
    showConfirmationDialog(
        title = UiR.string.dialog_overlay_title_warning,
        message = R.string.warning_dialog_message_close_without_saving,
        onOkPressed = onOkPressed,
    )

internal fun BaseOverlay.showDeleteEventWithAssociatedActionsDialog(onOkPressed: () -> Unit): Unit =
    showConfirmationDialog(
        title = UiR.string.dialog_overlay_title_warning,
        message = R.string.warning_dialog_message_event_delete_associated_action,
        onOkPressed = onOkPressed,
    )

internal fun BaseOverlay.showDeleteConditionsWithAssociatedActionsDialog(onOkPressed: () -> Unit): Unit =
    showConfirmationDialog(
        title = UiR.string.dialog_overlay_title_warning,
        message = R.string.warning_dialog_message_condition_delete_associated_action,
        onOkPressed = onOkPressed,
    )

internal fun BaseOverlay.showDeleteConfirmationDialog(onOkPressed: () -> Unit): Unit =
    showConfirmationDialog(
        title = UiR.string.dialog_overlay_title_warning,
        message = R.string.warning_dialog_message_delete,
        onOkPressed = onOkPressed,
    )

private fun BaseOverlay.showConfirmationDialog(@StringRes title: Int, @StringRes message: Int, onOkPressed: () -> Unit) {
    context.createMacrionMessageDialog(
        title = title,
        message = message,
        cancelLabel = android.R.string.cancel,
        onConfirm = { if (overlayManager.isCurrentOverlay(this)) onOkPressed() },
    ).showAsOwnedOverlay(lifecycle)
}

internal fun BaseOverlay.showCopyImageUnavailable() {
    context.createMacrionMessageDialog(
        title = UiR.string.dialog_overlay_title_warning,
        message = R.string.message_copy_image_unavailable,
        onConfirm = {},
    ).showAsOwnedOverlay(lifecycle)
}
