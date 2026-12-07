/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.conditiontry
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

import android.view.KeyEvent
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.material3.MaterialTheme
import io.github.vibhor1102.macrion.core.base.extensions.toNaturalString
import io.github.vibhor1102.macrion.core.base.isStopScenarioKey
import io.github.vibhor1102.macrion.core.common.overlays.base.viewModels
import io.github.vibhor1102.macrion.core.common.overlays.menu.ComposeOverlayMenuHost
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenu
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.ui.R as UiR
import io.github.vibhor1102.macrion.feature.smart.debugging.R
import io.github.vibhor1102.macrion.feature.smart.debugging.di.DebuggingViewModelsEntryPoint
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.createDebugOverlayMenu
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.ScreenConditionResultUiState
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.view.DebugOverlayView
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class TryImageConditionOverlayMenu(
    private val scenario: Scenario,
    private val imageCondition: ScreenCondition,
    private val onNewThresholdSelected: (Int) -> Unit,
) : OverlayMenu() {
    private val viewModel: TryImageConditionViewModel by viewModels(
        entryPoint = DebuggingViewModelsEntryPoint::class.java,
        creator = { tryImageConditionViewModel() },
    )
    private var result by mutableStateOf<ScreenConditionResultUiState?>(null)
    private var thresholdText by mutableStateOf("")
    private var maxThreshold by mutableFloatStateOf(MAX_THRESHOLD)
    private var showOcrBoxes by mutableStateOf(false)

    private val isOcrCondition: Boolean =
        imageCondition is ScreenCondition.Text || imageCondition is ScreenCondition.Number

    override fun onCreateMenu(): ComposeOverlayMenuHost =
        createDebugOverlayMenu(
            context = context,
            contentWidthDp = 287,
            contentHeightDp = if (isOcrCondition) 190 else 152,
        ) { ResultPanel() }

    override fun onCreateOverlayView(): View = DebugOverlayView(context)

    override fun getMenuWindowWidth(): Int =
        (343 * context.resources.displayMetrics.density).toInt()

    override fun onCreate() {
        super.onCreate()
        viewModel.initializePreview(imageCondition)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.displayResults.collect { state ->
                        result = state
                        (screenOverlayView as? DebugOverlayView)?.setResults(state?.let(::listOf) ?: emptyList())
                    }
                }
                launch { viewModel.thresholdText.collect { thresholdText = it } }
                launch { viewModel.maxThreshold.collect { maxThreshold = it } }
                launch {
                    viewModel.showOcrBoxes.collect { show ->
                        showOcrBoxes = show
                        (screenOverlayView as? DebugOverlayView)?.setShowOcrBoxes(isOcrCondition && show)
                    }
                }
            }
        }
    }

    override fun onStart() = viewModel.startTry(context, scenario, imageCondition)

    override fun onStop() {
        viewModel.stopTry()
        viewModel.takeThresholdChange()?.let(onNewThresholdSelected)
    }

    override fun onMenuItemClicked(viewId: Int) {
        if (viewId == R.id.btn_back) { viewModel.stopTry(); back() }
    }
    override fun onKeyEvent(keyEvent: KeyEvent): Boolean {
        if (!keyEvent.isStopScenarioKey()) return false
        if (keyEvent.action == KeyEvent.ACTION_DOWN) { viewModel.stopTry(); back() }
        return true
    }

    @Composable private fun ResultPanel() {
        val textColor = colorResource(R.color.textTitle)
        val controlColor = colorResource(R.color.overlayMenuButtons)
        val dividerColor = MaterialTheme.colorScheme.outlineVariant
        val panelHeight = if (isOcrCondition) 190.dp else 152.dp
        Column(Modifier.width(287.dp).height(panelHeight).padding(start = 8.dp, end = 4.dp, top = 12.dp, bottom = 4.dp)) {
            Box(Modifier.fillMaxWidth().weight(1f)) {
                Row(Modifier.fillMaxWidth().fillMaxHeight()) {
                    ResultValue(context.getString(R.string.overlay_title_results), result?.resultText.orEmpty(), Modifier.weight(1f))
                    Box(Modifier.width(1.dp))
                    ResultValue(context.getString(R.string.overlay_title_threshold), thresholdText, Modifier.weight(1f))
                }
                Box(
                    Modifier
                        .align(Alignment.Center)
                        .fillMaxHeight()
                        .padding(vertical = 8.dp)
                        .width(1.dp)
                        .background(dividerColor),
                )
            }
            if (isOcrCondition) {
                OcrReadoutBar(
                    readoutText = formatOcrReadout(result),
                    boxesVisible = showOcrBoxes,
                    onToggleBoxes = viewModel::toggleShowOcrBoxes,
                    controlColor = controlColor,
                    textColor = textColor,
                )
            }
            Box(Modifier.fillMaxWidth().height(52.dp).padding(top = 4.dp)) {
                val minThreshold = if (imageCondition is ScreenCondition.Image)
                    ScreenCondition.Image.MIN_TOLERANCE.toFloat() else MIN_THRESHOLD
                Slider(
                    value = viewModel.getSelectedThreshold().toFloat().coerceIn(minThreshold, maxThreshold),
                    onValueChange = { viewModel.setThreshold(it.toInt()) },
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    valueRange = minThreshold..maxThreshold,
                    steps = (maxThreshold - minThreshold - 1).roundToInt().coerceAtLeast(0),
                    colors = SliderDefaults.colors(
                        thumbColor = controlColor,
                        activeTrackColor = controlColor,
                        inactiveTrackColor = controlColor.copy(alpha = 0.24f),
                    ),
                )
            }
        }
    }

    private fun formatOcrReadout(state: ScreenConditionResultUiState?): String {
        val rawText = state?.recognizedText?.takeIf { it.isNotEmpty() }
        return when (imageCondition) {
            is ScreenCondition.Number -> {
                val parsed = state?.parsedNumber
                when {
                    parsed != null && rawText != null ->
                        context.getString(R.string.overlay_ocr_read_number_label, parsed.toNaturalString(), rawText)
                    rawText != null ->
                        context.getString(R.string.overlay_ocr_raw_unparsed_label, rawText)
                    else -> context.getString(R.string.overlay_ocr_none_detected)
                }
            }
            is ScreenCondition.Text -> {
                if (rawText != null) context.getString(R.string.overlay_ocr_read_label, "\"$rawText\"")
                else context.getString(R.string.overlay_ocr_none_detected)
            }
            else -> ""
        }
    }

    @Composable
    private fun OcrReadoutBar(
        readoutText: String,
        boxesVisible: Boolean,
        onToggleBoxes: () -> Unit,
        controlColor: androidx.compose.ui.graphics.Color,
        textColor: androidx.compose.ui.graphics.Color,
    ) {
        val toggleDescription = context.getString(R.string.content_desc_overlay_ocr_boxes)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .padding(horizontal = 4.dp, vertical = 2.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                .padding(start = 8.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = readoutText,
                color = textColor,
                maxLines = 1,
                modifier = Modifier.weight(1f).basicMarquee(),
                style = TextStyle(
                    fontFamily = FontFamily.SansSerif,
                    fontWeight = FontWeight.Normal,
                    fontSize = 12.sp,
                    platformStyle = PlatformTextStyle(includeFontPadding = true),
                ),
            )
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(
                        if (boxesVisible) controlColor.copy(alpha = 0.24f)
                        else MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
                    )
                    .clickable(role = Role.Switch, onClick = onToggleBoxes)
                    .semantics { contentDescription = toggleDescription }
                    .padding(horizontal = 6.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(
                    painter = painterResource(UiR.drawable.ic_detect_in_area),
                    contentDescription = null,
                    tint = if (boxesVisible) controlColor else textColor.copy(alpha = 0.78f),
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = context.getString(R.string.overlay_ocr_boxes_toggle),
                    color = if (boxesVisible) controlColor else textColor.copy(alpha = 0.85f),
                    maxLines = 1,
                    style = TextStyle(
                        fontFamily = FontFamily.SansSerif,
                        fontWeight = FontWeight.Medium,
                        fontSize = 11.sp,
                        platformStyle = PlatformTextStyle(includeFontPadding = false),
                    ),
                )
            }
        }
    }

    @Composable private fun ResultValue(title: String, value: String, modifier: Modifier) {
        val color = colorResource(R.color.textTitle)
        Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                title,
                color = color,
                maxLines = 1,
                textAlign = TextAlign.Center,
                style = TextStyle(
                    fontFamily = FontFamily.SansSerif,
                    fontWeight = FontWeight.Medium,
                    fontSize = 16.sp,
                    platformStyle = PlatformTextStyle(includeFontPadding = true),
                ),
            )
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text(
                    value,
                    color = color,
                    maxLines = 1,
                    textAlign = TextAlign.Center,
                    style = TextStyle(
                        fontFamily = FontFamily.SansSerif,
                        fontWeight = FontWeight.Medium,
                        fontSize = 26.sp,
                        platformStyle = PlatformTextStyle(includeFontPadding = true),
                    ),
                )
            }
        }
    }
}
