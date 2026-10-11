/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.overlays.menu

import io.github.vibhor1102.macrion.core.ui.R

/** One order and icon vocabulary for loaded-macro controls in every mode. */
fun mainOverlayMenuButtons(
    run: OverlayMenuButton,
    settings: OverlayMenuButton,
    close: OverlayMenuButton,
    move: OverlayMenuButton,
    switcher: OverlayMenuButton? = null,
    home: OverlayMenuButton? = null,
    extras: List<OverlayMenuButton> = emptyList(),
): List<OverlayMenuButton> = buildList {
    add(run.copy(icon = R.drawable.ic_play_arrow, contentDescription = R.string.content_desc_start_macro_run))
    add(settings.copy(icon = R.drawable.ic_settings_filled))
    switcher?.let { add(it.copy(icon = R.drawable.ic_swap_horiz)) }
    addAll(extras)
    home?.let { add(it.copy(icon = R.drawable.ic_home, contentDescription = R.string.content_desc_open_home)) }
    add(close.copy(icon = R.drawable.ic_cancel, contentDescription = R.string.content_desc_close_loaded_macro))
    add(move.copy(icon = R.drawable.ic_move))
}
