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
package io.github.vibhor1102.macrion.core.common.overlays.menu.implementation

import android.content.Intent
import android.util.Log

import io.github.vibhor1102.macrion.core.base.extensions.safeStartActivity
import io.github.vibhor1102.macrion.core.common.overlays.menu.ComposeOverlayMenuHost
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenu
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenuButton
import io.github.vibhor1102.macrion.core.common.overlays.menu.createOverlayMenuLayout
import io.github.vibhor1102.macrion.core.common.overlays.R
import io.github.vibhor1102.macrion.core.ui.R as UiR


open class ActivityStarterOverlayMenu(
    private val intent: Intent,
    private val fallbackIntent: Intent? = null,
) : OverlayMenu() {

    private var cannotStart: Boolean = false

    override fun onCreate() {
        super.onCreate()
        if (isFinishingCreation) return

        if (context.safeStartActivity(intent)) return

        val fallback = fallbackIntent
        if (fallback != null && context.safeStartActivity(fallback)) return

        Log.e(TAG, "Can't start any of the activities")
        cannotStart = true
    }

    override fun onCreateMenu(): ComposeOverlayMenuHost =
        createOverlayMenuLayout(
            context,
            listOf(
                OverlayMenuButton(R.id.btn_back, UiR.drawable.ic_back, UiR.string.content_desc_go_back),
                OverlayMenuButton(R.id.btn_move, UiR.drawable.ic_move, UiR.string.content_desc_move_menu),
            ),
        )

    override fun onMenuItemClicked(viewId: Int) {
        if (viewId == R.id.btn_back) back()
    }
}

private const val TAG = "ActivityStarterOverlayMenu"
