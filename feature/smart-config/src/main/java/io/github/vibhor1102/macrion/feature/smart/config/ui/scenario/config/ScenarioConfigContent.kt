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
package io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.config

import android.content.Context
import android.view.ViewGroup
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.NavBarDialogContent
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.viewModels
import io.github.vibhor1102.macrion.core.ui.compose.MacrionAnimatedDescription
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTextField
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.di.ScenarioConfigViewModelsEntryPoint
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.computerate.ComputeRateLimiterCard
import kotlin.math.roundToInt
import io.github.vibhor1102.macrion.core.ui.R as UiR

@OptIn(ExperimentalMaterial3Api::class)
class ScenarioConfigContent(appContext: Context) : NavBarDialogContent(appContext) {
    private val viewModel: ScenarioConfigViewModel by viewModels(
        entryPoint = ScenarioConfigViewModelsEntryPoint::class.java,
        creator = { scenarioConfigViewModel() },
    )

    override fun onCreateView(container: ViewGroup): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MacrionTheme { this@ScenarioConfigContent.Content() } }
    }

    override fun onViewCreated() = Unit

    @Composable
    private fun Content() {
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainerLowest) {
            state?.let {
                val antiDetectionEnabledDescription = stringResource(UiR.string.dropdown_helper_text_anti_detection_enabled)
                val antiDetectionDisabledDescription = stringResource(UiR.string.dropdown_helper_text_anti_detection_disabled)
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ScenarioName(it.name)
                    SwitchCard(
                        stringResource(UiR.string.input_field_label_anti_detection),
                        if (it.randomizeChecked) antiDetectionEnabledDescription else antiDetectionDisabledDescription,
                        it.randomizeChecked,
                        viewModel::toggleRandomization,
                        animateDescription = true,
                    )
                    SwitchCard(
                        stringResource(R.string.field_scenario_keep_screen_on_title),
                        stringResource(if (it.keepScreenOnChecked) R.string.field_scenario_keep_screen_on_enabled
                        else R.string.field_scenario_keep_screen_on_disabled),
                        it.keepScreenOnChecked,
                        viewModel::toggleKeepScreenOn,
                    )
                    ComputeRateLimiterCard(
                        state = it.computeRateState,
                        description = R.string.field_scenario_fps_limit_desc,
                        onToggle = viewModel::toggleFpsLimiter,
                        onRateChanged = viewModel::setComputeRate,
                        onUnitChanged = viewModel::setComputeRateUnit,
                        dropdownDiagnosticComponent = "io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.config.ScenarioConfigContent",
                    )
                    DetectionQualityCard(it.qualityUiState)
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }

    @Composable
    private fun ScenarioName(repositoryName: String) {
        var name by rememberSaveable { mutableStateOf(repositoryName) }
        var focused by remember { mutableStateOf(false) }
        LaunchedEffect(repositoryName, focused) { if (!focused) name = repositoryName }
        val maxLength = context.resources.getInteger(UiR.integer.name_max_length)
        MacrionTextField(
            value = name,
            onValueChange = { value -> name = value; viewModel.setScenarioName(value) },
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
            label = stringResource(UiR.string.input_field_label_scenario_name),
            maxLength = maxLength,
        )
    }

    @Composable
    private fun SwitchCard(
        title: String,
        description: String,
        checked: Boolean,
        onToggle: () -> Unit,
        animateDescription: Boolean = false,
    ) {
        ElevatedCard(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(title, style = MaterialTheme.typography.bodyLarge)
                    if (animateDescription) MacrionAnimatedDescription(description)
                    else Text(description, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                VerticalDivider(Modifier.height(48.dp))
                Spacer(Modifier.width(12.dp))
                Switch(checked, { onToggle() })
            }
        }
    }

    @Composable
    private fun DetectionQualityCard(state: DetectionQualityUiState) {
        ElevatedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(stringResource(R.string.field_scenario_quality_title), style = MaterialTheme.typography.bodyLarge)
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalIconButton(viewModel::decreaseDetectionQuality, Modifier.size(48.dp)) {
                        Icon(painterResource(UiR.drawable.ic_chevron_right), null, Modifier.rotate(180f))
                    }
                    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.medium) {
                        Text(state.displayText, Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            color = MaterialTheme.colorScheme.onSecondaryContainer, style = MaterialTheme.typography.bodyLarge)
                    }
                    FilledTonalIconButton(viewModel::increaseDetectionQuality, Modifier.size(48.dp)) {
                        Icon(painterResource(UiR.drawable.ic_chevron_right), null)
                    }
                }
                Slider(
                    value = state.qualityValue,
                    onValueChange = { viewModel.setDetectionQuality(it.roundToInt()) },
                    modifier = Modifier.fillMaxWidth(),
                    valueRange = state.min..state.max,
                )
                HorizontalDivider()
                Text(
                    stringResource(R.string.field_scenario_quality_description),
                    Modifier.padding(top = 12.dp, bottom = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
