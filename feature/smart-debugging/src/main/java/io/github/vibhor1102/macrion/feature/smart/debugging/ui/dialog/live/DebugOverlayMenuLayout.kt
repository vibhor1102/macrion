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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live

import android.content.Context
import androidx.compose.runtime.Composable
import io.github.vibhor1102.macrion.core.common.overlays.menu.ComposeOverlayMenuHost
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenuButton
import io.github.vibhor1102.macrion.core.common.overlays.menu.createOverlayMenuLayout
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.feature.smart.debugging.R

internal fun createDebugOverlayMenu(
    context: Context,
    contentWidthDp: Int,
    contentHeightDp: Int,
    extraButtons: List<OverlayMenuButton> = emptyList(),
    content: @Composable () -> Unit,
): ComposeOverlayMenuHost {
    return createOverlayMenuLayout(
        context = context,
        buttons = buildList {
            add(OverlayMenuButton(R.id.btn_back, R.drawable.ic_back, R.string.content_desc_go_back))
            add(OverlayMenuButton(R.id.btn_hide_overlay, R.drawable.ic_visible_on, R.string.content_desc_toggle_overlay_visibility))
            addAll(extraButtons)
            add(OverlayMenuButton(R.id.btn_move, R.drawable.ic_move, R.string.content_desc_move_menu))
        },
        content = { MacrionTheme { content() } },
        contentWidthDp = contentWidthDp,
        contentHeightDp = contentHeightDp,
    )
}
