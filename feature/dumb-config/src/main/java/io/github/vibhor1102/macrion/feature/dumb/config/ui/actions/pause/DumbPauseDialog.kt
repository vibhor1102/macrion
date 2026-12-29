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
package io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.pause

import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.core.common.overlays.base.viewModels
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.ui.compose.MacrionPauseEditor
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.feature.dumb.config.R
import io.github.vibhor1102.macrion.feature.dumb.config.di.DumbConfigViewModelsEntryPoint
import io.github.vibhor1102.macrion.core.ui.R as UiR

class DumbPauseDialog(
    private val dumbPause: DumbAction.DumbPause,
    private val onConfirmClicked: (DumbAction.DumbPause) -> Unit,
    private val onDeleteClicked: (DumbAction.DumbPause) -> Unit,
    private val onDismissClicked: () -> Unit,
) : OverlayDialog(UiR.style.AppTheme) {
    private val viewModel: DumbPauseViewModel by viewModels(
        entryPoint = DumbConfigViewModelsEntryPoint::class.java,
        creator = { dumbPauseViewModel() },
    )

    override fun onCreateView(): ViewGroup {
        viewModel.initializeDraft(dumbPause)
        return ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { MacrionTheme { this@DumbPauseDialog.Content() } }
        }
    }

    @Composable
    private fun Content() {
        val draft by viewModel.draft.collectAsStateWithLifecycle()
        val state = draft ?: return
        MacrionPauseEditor(
            title = context.getString(R.string.item_title_dumb_pause),
            name = state.action.name,
            duration = state.duration.text,
            selectedUnit = state.duration.unit,
            nameLabel = context.getString(UiR.string.input_field_label_name),
            durationLabel = context.getString(UiR.string.input_field_label_pause_duration),
            unitLabel = context.getString(UiR.string.dropdown_label_time_unit),
            nameError = state.action.name.isBlank(),
            durationError = state.action.pauseDurationMs <= 0,
            saveEnabled = state.action.isValid(),
            maxNameLength = context.resources.getInteger(UiR.integer.name_max_length),
            onNameChanged = viewModel::setName,
            onDurationChanged = viewModel::setDuration,
            onUnitChanged = viewModel::setTimeUnit,
            onDismiss = {
                onDismissClicked()
                back()
            },
            onDelete = {
                viewModel.getEditedDumbPause()?.let(onDeleteClicked)
                back()
            },
            onSave = {
                viewModel.getEditedDumbPause()?.takeIf { it.isValid() }?.let { pause ->
                    viewModel.saveLastConfig(context)
                    onConfirmClicked(pause)
                    back()
                }
            },
        )
    }
}
