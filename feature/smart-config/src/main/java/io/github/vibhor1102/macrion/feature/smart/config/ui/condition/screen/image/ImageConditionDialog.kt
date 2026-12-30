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

import io.github.vibhor1102.macrion.core.ui.compose.OverlayDialogShape

import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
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
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.IN_AREA
import io.github.vibhor1102.macrion.core.domain.model.WHOLE_SCREEN
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTextField
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.computerate.ComputeRateLimiterCard
import io.github.vibhor1102.macrion.feature.smart.config.di.ScenarioConfigViewModelsEntryPoint
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.compose.tutorialAnchor
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.dialogs.showCloseWithoutSavingDialog
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.dialogs.showDeleteConditionsWithAssociatedActionsDialog
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.OnConditionConfigCompleteListener
import io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.areaselector.ConditionAreaSelectorMenu
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import io.github.vibhor1102.macrion.core.ui.R as UiR

class ImageConditionDialog(private val listener: OnConditionConfigCompleteListener) : OverlayDialog(R.style.ScenarioConfigTheme) {
    override fun tutorialMonitoringTag(): String = MonitoredOverlayType.IMAGE_CONDITION.name
    private val viewModel: ImageConditionViewModel by viewModels(
        entryPoint = ScenarioConfigViewModelsEntryPoint::class.java,
        creator = { imageConditionViewModel() },
    )

    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MacrionTheme { this@ImageConditionDialog.Content() } }
    }
    override fun onDialogCreated(dialog: Dialog) {
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.CREATED) {
            viewModel.isEditingCondition.collect { if (!it) { Log.e(TAG, "Closing ImageConditionDialog because there is no condition edited"); finish() } }
        } }
    }

    @Composable private fun Content() {
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        val ui = state ?: return
        var name by rememberSaveable(ui.id) { mutableStateOf(ui.name) }
        Surface(
            shape = OverlayDialogShape,
            modifier = Modifier.fillMaxWidth().heightIn(max = 600.dp), color = MaterialTheme.colorScheme.surfaceContainerLowest) {
            Column {
                TopBar(ui.canBeSaved)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    MacrionTextField(name, { name = it; viewModel.setName(it) }, context.getString(R.string.generic_name),
                        isError = ui.nameError, maxLength = context.resources.getInteger(UiR.integer.name_max_length))
                    PreviewCard(ui.bitmap, ui.shouldBeDetected)
                    DetectionCard(ui.detectionType)
                    ThresholdCard(ui.threshold)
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

    @Composable private fun PreviewCard(bitmap: android.graphics.Bitmap?, visible: Boolean) {
        ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                if (bitmap != null) Image(bitmap.asImageBitmap(), context.getString(R.string.content_desc_image_condition),
                    Modifier.widthIn(min = 50.dp, max = 400.dp).heightIn(min = 100.dp, max = 600.dp), contentScale = ContentScale.Fit)
                else Icon(painterResource(UiR.drawable.ic_cancel), null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.error)
            }
            HorizontalDivider()
            VisibilityField(visible)
        } }
    }

    @Composable private fun VisibilityField(visible: Boolean) {
        Row(
            Modifier
                .fillMaxWidth()
                .tutorialAnchor(
                    MonitoredViewType.SCREEN_CONDITION_DIALOG_FIELD_VISIBILITY,
                    onClick = viewModel::toggleShouldBeDetected,
                )
                .clickable(onClick = viewModel::toggleShouldBeDetected)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(context.getString(R.string.field_condition_visibility_title), style = MaterialTheme.typography.titleSmall)
                Text(context.getString(if (visible) R.string.field_condition_visibility_desc_present else R.string.field_condition_visibility_desc_absent),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(visible, { viewModel.toggleShouldBeDetected() })
        }
    }

    @Composable private fun DetectionCard(state: DetectionTypeState) {
        ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(context.getString(R.string.field_detection_type_title), style = MaterialTheme.typography.titleSmall)
                    val description = when (state.type) {
                        EXACT -> R.string.field_detection_type_desc_exact
                        WHOLE_SCREEN -> R.string.field_detection_type_desc_screen
                        IN_AREA -> R.string.field_select_detection_area_title
                        else -> null
                    }
                    description?.let {
                        Text(
                            text = context.getString(it),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                DetectionTypeButtons(state.type)
            }
            HorizontalDivider(Modifier.padding(top = 8.dp))
            AreaSelector(state)
        } }
    }

    @Composable private fun DetectionTypeButtons(selected: Int) {
        val shape = RoundedCornerShape(20.dp)
        Row(Modifier.height(32.dp).clip(shape).border(1.dp, MaterialTheme.colorScheme.outline, shape)) {
            listOf(EXACT to UiR.drawable.ic_detect_exact, WHOLE_SCREEN to UiR.drawable.ic_detect_whole_screen,
                IN_AREA to UiR.drawable.ic_detect_in_area).forEachIndexed { index, item ->
                if (index > 0) Box(Modifier.width(1.dp).fillMaxHeight().background(MaterialTheme.colorScheme.outline))
                Box(Modifier.width(40.dp).fillMaxHeight().background(if (selected == item.first)
                    MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                    .then(
                        if (item.first == IN_AREA) {
                            Modifier.tutorialAnchor(
                                MonitoredViewType.SCREEN_CONDITION_DIALOG_FIELD_TYPE_ITEM_IN_AREA,
                                onClick = { viewModel.setDetectionType(IN_AREA) },
                            )
                        } else Modifier
                    )
                    .clickable { viewModel.setDetectionType(item.first) },
                    contentAlignment = Alignment.Center) {
                    Icon(painterResource(item.second), null, Modifier.size(18.dp))
                }
            }
        }
    }

    @Composable private fun AreaSelector(state: DetectionTypeState) {
        val enabled = state.type == IN_AREA
        val color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f)
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 62.dp)
                .then(
                    if (enabled) {
                        Modifier.tutorialAnchor(
                            MonitoredViewType.SCREEN_CONDITION_DIALOG_FIELD_AREA_SELECTOR,
                            onClick = ::showDetectionAreaSelector,
                        )
                    } else Modifier
                )
                .clickable(enabled, onClick = ::showDetectionAreaSelector)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(context.getString(R.string.field_select_detection_area_title), style = MaterialTheme.typography.titleSmall, color = color)
                Text(state.areaText, style = MaterialTheme.typography.bodySmall, color = color.copy(alpha = 0.75f))
            }
            Icon(painterResource(UiR.drawable.ic_chevron_right), null, tint = color)
        }
    }

    @Composable private fun ThresholdCard(value: Int) {
        val maxThreshold by viewModel.maxThreshold.collectAsStateWithLifecycle()
        val minThreshold = ScreenCondition.Image.MIN_TOLERANCE.toFloat()
        val selected = value.toFloat().coerceIn(minThreshold, maxThreshold)
        ElevatedCard(Modifier.fillMaxWidth()) { Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(context.getString(R.string.generic_condition_threshold_title), style = MaterialTheme.typography.titleSmall)
                Text("${selected.roundToInt()}%", style = MaterialTheme.typography.bodyMedium)
            }
            Slider(
                value = selected,
                onValueChange = { viewModel.setThreshold(it.roundToInt()) },
                valueRange = minThreshold..maxThreshold,
                steps = (maxThreshold - minThreshold - 1).roundToInt().coerceAtLeast(0),
            )
        } }
    }

    override fun back() {
        if (viewModel.hasUnsavedModifications()) { showCloseWithoutSavingDialog { listener.onDismissClicked(); super.back() }; return }
        listener.onDismissClicked(); super.back()
    }
    private fun save() { listener.onConfirmClicked(); super.back() }
    private fun onDeleteClicked() {
        if (viewModel.isConditionRequiredByAction()) showDeleteConditionsWithAssociatedActionsDialog(::confirmDelete)
        else confirmDelete()
    }
    private fun confirmDelete() { listener.onDeleteClicked(); super.back() }
    private fun showDetectionAreaSelector() = overlayManager.navigateTo(context, ConditionAreaSelectorMenu(
        helpTip = Tip.IMAGE_DETECTION_AREA,
        onAreaSelected = viewModel::setDetectionArea), true)
}

private const val TAG = "ImageConditionDialog"
