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
package io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.text

import io.github.vibhor1102.macrion.core.ui.compose.OverlayDialogShape

import android.util.Log
import android.view.View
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import android.app.Dialog
import io.github.vibhor1102.macrion.core.common.overlays.base.viewModels
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.Tip
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredOverlayType
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredViewType
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTextField
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.computerate.ComputeRateLimiterCard
import io.github.vibhor1102.macrion.feature.smart.config.di.ScenarioConfigViewModelsEntryPoint
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.compose.tutorialAnchor
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.compose.tutorialTextAnchor
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.dialogs.showCloseWithoutSavingDialog
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.dialogs.showDeleteConditionsWithAssociatedActionsDialog
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.OnConditionConfigCompleteListener
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.areaselector.ConditionAreaSelectorMenu
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.image.MAX_THRESHOLD
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.text.alphabet.AlphabetActivity
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import io.github.vibhor1102.macrion.core.ui.R as UiR

class TextConditionDialog(private val listener: OnConditionConfigCompleteListener) : OverlayDialog(R.style.ScenarioConfigTheme) {
    override fun tutorialMonitoringTag(): String = MonitoredOverlayType.TEXT_CONDITION.name
    private val viewModel: TextConditionViewModel by viewModels(
        entryPoint = ScenarioConfigViewModelsEntryPoint::class.java,
        creator = { textConditionViewModel() },
    )

    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MacrionTheme { this@TextConditionDialog.Content() } }
    }
    override fun onDialogCreated(dialog: Dialog) {
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.CREATED) {
            viewModel.isEditingCondition.collect { if (!it) { Log.e(TAG, "Closing TextConditionDialog because there is no condition edited"); finish() } }
        } }
    }

    @Composable private fun Content() {
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        val ui = state ?: return
        var name by rememberSaveable(ui.id) { mutableStateOf(ui.name) }
        var textToDetect by rememberSaveable(ui.id) { mutableStateOf(ui.textToSearch) }
        Surface(
            shape = OverlayDialogShape,
            modifier = Modifier.fillMaxWidth().heightIn(max = 600.dp), color = MaterialTheme.colorScheme.surfaceContainerLowest) {
            Column {
                TopBar(ui.canBeSaved)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    MacrionTextField(name, { name = it; viewModel.setName(it) }, context.getString(R.string.generic_name),
                        isError = ui.nameError, maxLength = context.resources.getInteger(UiR.integer.name_max_length))
                    ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(vertical = 8.dp)) {
                        TextToDetectField(textToDetect) { textToDetect = it; viewModel.setTextToDetect(it) }
                        SelectorField(context.getString(R.string.field_text_detection_alphabet_title), ui.alphabetDesc, false, ::showAlphabetSelectionDialog)
                        HorizontalDivider()
                        VisibilityField(ui.shouldBeDetectedChecked)
                    } }
                    ElevatedCard(Modifier.fillMaxWidth()) {
                        SelectorField(
                            context.getString(R.string.generic_detection_area_title),
                            ui.detectionAreaDescription,
                            ui.detectionAreaError,
                            ::showDetectionAreaSelector,
                            modifier = Modifier.tutorialAnchor(
                                MonitoredViewType.TEXT_CONDITION_DIALOG_FIELD_AREA_SELECTOR,
                                onClick = ::showDetectionAreaSelector,
                            ),
                        )
                    }
                    ThresholdCard(ui.detectionThreshold)
                    ComputeRateLimiterCard(
                        description = R.string.field_condition_fps_limit_desc,
                        state = ui.computeRateState,
                        onToggle = viewModel::toggleLimiter,
                        onRateChanged = viewModel::setComputeRate,
                        onUnitChanged = viewModel::setComputeRateUnit,
                    )
                }
            }
        }
    }

    @Composable private fun TopBar(saveEnabled: Boolean) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = ::back) { Icon(painterResource(UiR.drawable.ic_cancel), null) }
            Text(context.getString(R.string.dialog_title_condition_config), Modifier.weight(1f).padding(horizontal = 8.dp),
                style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Clip)
            FilledTonalIconButton(onClick = ::onDeleteClicked) { Icon(painterResource(UiR.drawable.ic_delete), null) }
            Spacer(Modifier.width(8.dp))
            FilledIconButton(
                onClick = ::save,
                enabled = saveEnabled,
                modifier = Modifier.tutorialAnchor(
                    MonitoredViewType.SCREEN_CONDITION_DIALOG_BUTTON_SAVE,
                    onClick = ::save,
                    enabled = saveEnabled,
                ),
            ) { Icon(painterResource(UiR.drawable.ic_save_filled), null) }
        }
    }

    @Composable private fun TextToDetectField(value: String, onValueChange: (String) -> Unit) {
        val focusRequester = remember { FocusRequester() }
        Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            MacrionTextField(
                value,
                onValueChange,
                context.getString(R.string.field_text_to_detect_label),
                Modifier
                    .focusRequester(focusRequester)
                    .tutorialAnchor(
                        MonitoredViewType.TEXT_CONDITION_DIALOG_FIELD_TEXT_TO_DETECT,
                        onClick = { focusRequester.requestFocus() },
                    )
                    .tutorialTextAnchor(
                        MonitoredViewType.TEXT_CONDITION_DIALOG_FIELD_TEXT_TO_DETECT,
                        text = value,
                    ),
                maxLength = context.resources.getInteger(UiR.integer.text_condition_max_length),
                trimWhitespace = false,
            )
        }
    }

    @Composable private fun SelectorField(
        title: String,
        description: String,
        error: Boolean,
        onClick: () -> Unit,
        modifier: Modifier = Modifier,
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .then(modifier)
                .clickable(onClick = onClick)
                .heightIn(min = 62.dp)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(description, style = MaterialTheme.typography.bodySmall,
                    color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(painterResource(UiR.drawable.ic_chevron_right), null)
        }
    }

    @Composable private fun VisibilityField(checked: Boolean) {
        Row(Modifier.fillMaxWidth().clickable { viewModel.toggleShouldBeDetected() }
            .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(context.getString(R.string.field_condition_visibility_title), style = MaterialTheme.typography.titleSmall)
                Text(context.getString(if (checked) R.string.field_condition_visibility_desc_present
                    else R.string.field_condition_visibility_desc_absent), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked, onCheckedChange = { viewModel.toggleShouldBeDetected() })
        }
    }

    @Composable private fun ThresholdCard(value: Int) {
        val maxThreshold by viewModel.maxThreshold.collectAsStateWithLifecycle()
        ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(context.getString(R.string.generic_condition_threshold_title), style = MaterialTheme.typography.titleSmall)
                Text("$value%", style = MaterialTheme.typography.bodyMedium)
            }
            Slider(
                value = value.toFloat().coerceIn(0f, maxThreshold),
                onValueChange = { viewModel.setThreshold(it.roundToInt()) },
                valueRange = 0f..maxThreshold,
                steps = (maxThreshold.roundToInt() - 1).coerceAtLeast(0),
            )
        } }
    }

    override fun back() {
        if (viewModel.hasUnsavedModifications()) { showCloseWithoutSavingDialog { listener.onDismissClicked(); super.back() }; return }
        listener.onDismissClicked(); super.back()
    }
    private fun save() { listener.onConfirmClicked(); super.back() }
    private fun onDeleteClicked() {
        if (viewModel.isConditionRequiredByAction()) showDeleteConditionsWithAssociatedActionsDialog(::onConfirmDelete)
        else onConfirmDelete()
    }
    private fun onConfirmDelete() { listener.onDeleteClicked(); super.back() }
    private fun showDetectionAreaSelector() = overlayManager.navigateTo(context,
        ConditionAreaSelectorMenu(helpTip = Tip.TEXT_DETECTION_AREA,
            onAreaSelected = viewModel::setDetectionArea), true)
    private fun showAlphabetSelectionDialog() = context.startActivity(
        AlphabetActivity.getStartIntent(context, AlphabetActivity.MODE_SELECTION))
}

private const val TAG = "TextConditionDialog"
