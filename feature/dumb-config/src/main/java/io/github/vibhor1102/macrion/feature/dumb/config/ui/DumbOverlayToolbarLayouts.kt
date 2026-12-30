package io.github.vibhor1102.macrion.feature.dumb.config.ui

import android.content.Context
import io.github.vibhor1102.macrion.core.common.overlays.menu.ComposeOverlayMenuHost
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenuButton
import io.github.vibhor1102.macrion.core.common.overlays.menu.createOverlayMenuLayout
import io.github.vibhor1102.macrion.feature.dumb.config.R
import io.github.vibhor1102.macrion.core.common.overlays.R as OverlaysR
import io.github.vibhor1102.macrion.core.ui.R as UiR

fun createDumbBriefOverlayToolbar(context: Context): ComposeOverlayMenuHost = createOverlayMenuLayout(
    context,
    listOf(
        OverlayMenuButton(R.id.btn_back, UiR.drawable.ic_back, UiR.string.content_desc_go_back),
        OverlayMenuButton(R.id.btn_record, UiR.drawable.ic_gesture_record),
        OverlayMenuButton(R.id.btn_add, UiR.drawable.ic_add, R.string.content_desc_add_action),
        OverlayMenuButton(OverlaysR.id.btn_hide_overlay, UiR.drawable.ic_visible_on, R.string.content_desc_toggle_overlay_preview),
        OverlayMenuButton(OverlaysR.id.btn_move, UiR.drawable.ic_move, UiR.string.content_desc_move_menu),
    ),
)
