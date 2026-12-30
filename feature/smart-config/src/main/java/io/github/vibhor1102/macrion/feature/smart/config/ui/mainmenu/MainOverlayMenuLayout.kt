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
package io.github.vibhor1102.macrion.feature.smart.config.ui.mainmenu

import io.github.vibhor1102.macrion.core.common.overlays.menu.ComposeOverlayMenuHost
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenuContentAnchor
import io.github.vibhor1102.macrion.core.common.overlays.menu.findOverlayView

import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.isVisible
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenuButton
import io.github.vibhor1102.macrion.core.common.overlays.menu.createOverlayMenuLayout
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredViewType
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.compose.tutorialAnchor
import io.github.vibhor1102.macrion.feature.smart.config.ui.mainmenu.debugging.LiveDebuggingUiState
import io.github.vibhor1102.macrion.core.common.overlays.R as OverlaysR
import io.github.vibhor1102.macrion.core.ui.R as UiR

internal class MainMenuViews(
    val root: ComposeOverlayMenuHost,
    val errorBadge: OverlayMenuContentAnchor,
) {
    val menuItems: ViewGroup = root.findOverlayView(OverlaysR.id.menu_items)
    val btnPlay: View = root.findOverlayView(R.id.btn_play)
    val btnStop: View = root.findOverlayView(R.id.btn_stop)
    val btnClickList: View = root.findOverlayView(R.id.btn_click_list)
    val btnSwitchScenario: View = root.findOverlayView(R.id.btn_switch_scenario)
    val btnOpenHome: View = root.findOverlayView(R.id.btn_open_home)
    val btnMove: View = root.findOverlayView(OverlaysR.id.btn_move)
    val layoutDebug: View = root.findOverlayView(R.id.layout_debug)
}

internal fun createMainOverlayMenu(
    context: Context,
    debugContent: @Composable () -> Unit,
    playPauseContent: @Composable () -> Unit,
): MainMenuViews {
    val errorBadgeAnchor = OverlayMenuContentAnchor(context, initiallyVisible = false).apply {
        id = R.id.error_badge
    }

    val root = createOverlayMenuLayout(
        context = context,
        buttons = listOf(
            OverlayMenuButton(R.id.btn_play, UiR.drawable.ic_play_arrow, UiR.string.content_desc_play_pause_scenario),
            OverlayMenuButton(R.id.btn_stop, UiR.drawable.ic_stop, UiR.string.content_desc_stop_clicker),
            OverlayMenuButton(R.id.btn_click_list, UiR.drawable.ic_settings_filled, R.string.content_desc_open_event_list),
            OverlayMenuButton(R.id.btn_switch_scenario, UiR.drawable.ic_swap_horiz, R.string.content_desc_switch_scenario),
            OverlayMenuButton(R.id.btn_open_home, R.drawable.ic_home, R.string.content_desc_open_home),
            OverlayMenuButton(OverlaysR.id.btn_move, UiR.drawable.ic_move, UiR.string.content_desc_move_menu),
        ),
        content = { MacrionTheme { debugContent() } },
        contentWidthDp = 200,
        contentHeightDp = 100,
        contentInitiallyVisible = false,
        contentId = R.id.layout_debug,
        buttonModifier = { button, performClick ->
            when (button.id) {
                R.id.btn_play -> Modifier.tutorialAnchor(
                    MonitoredViewType.MAIN_MENU_BUTTON_PLAY,
                    onClick = performClick,
                )
                R.id.btn_click_list -> Modifier.tutorialAnchor(
                    MonitoredViewType.MAIN_MENU_BUTTON_CONFIG,
                    onClick = performClick,
                )
                else -> Modifier
            }
        },
        buttonContent = { button ->
            MacrionTheme {
                Box(Modifier.fillMaxWidth().fillMaxHeight(), contentAlignment = Alignment.Center) {
                    if (button.id == R.id.btn_play) {
                        playPauseContent()
                        if (errorBadgeAnchor.composeVisibility == View.VISIBLE) {
                            Box(
                                Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 8.dp, end = 10.dp)
                                    .size(6.dp)
                                    .background(MaterialTheme.colorScheme.error, CircleShape),
                            )
                        }
                    } else {
                        Icon(
                            painterResource(button.icon), null, Modifier.size(40.dp),
                            tint = colorResource(io.github.vibhor1102.macrion.core.ui.R.color.overlayMenuButtons),
                        )
                    }
                }
            }
        },
    )
    root.findOverlayView<View>(R.id.btn_switch_scenario).isVisible = false
    root.findOverlayView<View>(R.id.btn_open_home).isVisible = false
    return MainMenuViews(root, errorBadgeAnchor)
}


@Composable
internal fun MainLiveDebugPanel(state: LiveDebuggingUiState?) {
    val primary = colorResource(UiR.color.overlayViewPrimary)
    val iconColor = colorResource(UiR.color.overlayMenuButtons)
    val divider = primary.copy(alpha = 19f / 255f)
    val normal = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        platformStyle = PlatformTextStyle(includeFontPadding = true),
    )
    val small = normal.copy(fontSize = 13.sp)

    Box(Modifier.width(200.dp).height(100.dp)) {
        Box(Modifier.width(2.dp).fillMaxHeight().background(divider))
        Column(Modifier.fillMaxWidth().fillMaxHeight()) {
            Row(
                Modifier.fillMaxWidth().weight(1f).padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                state?.let { Icon(painterResource(it.eventIcon), null, Modifier.size(24.dp), tint = iconColor) }
                Text(
                    state?.eventName.orEmpty(),
                    Modifier.weight(1f).padding(start = 8.dp).basicMarquee(),
                    color = primary,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                    style = normal,
                )
            }
            HorizontalDivider(thickness = 2.dp, color = divider)
            Row(Modifier.fillMaxWidth().weight(1f), verticalAlignment = Alignment.CenterVertically) {
                DebugMetric(UiR.drawable.ic_confirm, state?.eventFulfilledCount, small, Modifier.weight(1f), iconColor, primary)
                Spacer(Modifier.width(2.dp).fillMaxHeight().background(divider))
                DebugMetric(UiR.drawable.ic_duration, state?.eventDuration, small, Modifier.weight(1f), iconColor, primary)
            }
            HorizontalDivider(thickness = 2.dp, color = divider)
            Row(
                Modifier.fillMaxWidth().weight(1f).padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                state?.actions?.forEach { action ->
                    Icon(
                        painterResource(action.icon),
                        null,
                        Modifier.width(32.dp).height(24.dp).padding(horizontal = 4.dp),
                        tint = primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun DebugMetric(
    icon: Int,
    value: String?,
    style: TextStyle,
    modifier: Modifier,
    iconColor: Color,
    textColor: Color,
) {
    Row(modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (value != null) Icon(painterResource(icon), null, Modifier.size(20.dp), tint = iconColor)
        Text(value.orEmpty(), Modifier.padding(start = 4.dp), color = textColor, maxLines = 1, style = style)
    }
}
