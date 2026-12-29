/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.config.ui.counter.creation

import io.github.vibhor1102.macrion.core.ui.compose.OverlayDialogShape

import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.core.common.overlays.base.viewModels
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredOverlayType
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTextField
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.ui.compose.macrionDoneKeyboardActions
import io.github.vibhor1102.macrion.core.ui.compose.macrionDoneKeyboardOptions
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.di.ScenarioConfigViewModelsEntryPoint
import io.github.vibhor1102.macrion.core.ui.R as UiR

class CounterCreationDialog : OverlayDialog(R.style.ScenarioConfigTheme) {
    override fun tutorialMonitoringTag(): String = MonitoredOverlayType.COUNTER_CREATION.name

    private val viewModel: CountersCreationViewModel by viewModels(
        entryPoint = ScenarioConfigViewModelsEntryPoint::class.java,
        creator = { counterCreationViewModel() },
    )

    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MacrionTheme { this@CounterCreationDialog.Content() } }
    }

@Composable
    private fun Content() {
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        val name by viewModel.name.collectAsStateWithLifecycle()

        Surface(
            shape = OverlayDialogShape,
            
            modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
        ) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow)
                        .padding(horizontal = 8.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = ::back) { Icon(painterResource(UiR.drawable.ic_cancel), null) }
                    Text(
                        context.getString(R.string.dialog_title_new_counter),
                        Modifier.weight(1f).padding(horizontal = 8.dp),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    FilledIconButton(
                        enabled = state?.canBeSaved == true && viewModel.numberInput.isValid,
                        onClick = { viewModel.createCounter(); back() },
                    ) { Icon(painterResource(UiR.drawable.ic_save_filled), null) }
                }
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    MacrionTextField(
                        value = name.orEmpty(),
                        onValueChange = viewModel::setName,
                        label = context.getString(R.string.generic_name),
                        isError = state?.nameError == true,
                        maxLength = context.resources.getInteger(UiR.integer.name_max_length),
                    )
                    if (state?.nameError == true) {
                        Text(
                            context.getString(R.string.field_counter_name_already_declared),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    OutlinedTextField(
                        value = viewModel.startingValueText(),
                        onValueChange = viewModel::setStartingValueText,
                        isError = !viewModel.numberInput.isValid,
                        label = { Text(context.getString(R.string.field_new_counter_starting_value)) },
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = macrionDoneKeyboardOptions(KeyboardType.Decimal),
                        keyboardActions = macrionDoneKeyboardActions(),
                        singleLine = true,
                    )
                    Spacer(Modifier.height(8.dp))
                }
            }
        }
    }
}
