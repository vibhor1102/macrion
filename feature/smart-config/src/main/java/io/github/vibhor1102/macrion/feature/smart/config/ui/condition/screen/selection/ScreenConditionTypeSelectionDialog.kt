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
package io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.selection

import android.view.ViewGroup
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredOverlayType
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredViewType
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.compose.TutorialChoiceList
import io.github.vibhor1102.macrion.core.ui.R as UiR

class ScreenConditionTypeSelectionDialog(
    private val choices: List<ScreenConditionTypeChoice>,
    private val onChoiceSelectedListener: (ScreenConditionTypeChoice) -> Unit,
    private val onCancelledListener: (() -> Unit)? = null,
) : OverlayDialog(UiR.style.AppTheme) {
    override fun tutorialMonitoringTag(): String = MonitoredOverlayType.SCREEN_CONDITION_TYPE_SELECTION.name

    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MacrionTheme {
            TutorialChoiceList(
                title = R.string.dialog_title_screen_condition_type,
                choices = choices,
                onDismiss = ::cancel,
                onChoiceSelected = { back(); onChoiceSelectedListener(it) },
                monitoredType = { choice ->
                    when (choice) {
                        ScreenConditionTypeChoice.OnColorDetected -> MonitoredViewType.SCREEN_CONDITION_TYPE_SELECTION_COLOR
                        ScreenConditionTypeChoice.OnImageDetected -> MonitoredViewType.SCREEN_CONDITION_TYPE_SELECTION_IMAGE
                        ScreenConditionTypeChoice.OnNumberDetected -> MonitoredViewType.SCREEN_CONDITION_TYPE_SELECTION_NUMBER
                        ScreenConditionTypeChoice.OnTextDetected -> MonitoredViewType.SCREEN_CONDITION_TYPE_SELECTION_TEXT
                    }
                },
            )
        } }
    }
private fun cancel() { onCancelledListener?.invoke(); back() }
}
