package io.github.vibhor1102.macrion.feature.smart.config.ui

import android.content.Context
import io.github.vibhor1102.macrion.core.common.overlays.menu.ComposeOverlayMenuHost
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenuButton
import io.github.vibhor1102.macrion.core.common.overlays.menu.createOverlayMenuLayout
import io.github.vibhor1102.macrion.feature.smart.config.R

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.vibhor1102.macrion.core.common.overlays.R as OverlaysR
import io.github.vibhor1102.macrion.core.ui.R as UiR

fun createValidationOverlayToolbar(context: Context): ComposeOverlayMenuHost = createOverlayMenuLayout(
    context,
    listOf(
        OverlayMenuButton(R.id.btn_confirm, UiR.drawable.ic_confirm, UiR.string.content_desc_confirm),
        OverlayMenuButton(R.id.btn_cancel, UiR.drawable.ic_cancel, UiR.string.content_desc_go_back),
        OverlayMenuButton(OverlaysR.id.btn_hide_overlay, UiR.drawable.ic_visible_on),
        OverlayMenuButton(R.id.btn_help, UiR.drawable.ic_help),
        OverlayMenuButton(OverlaysR.id.btn_move, UiR.drawable.ic_move, UiR.string.content_desc_move_menu),
    ),
)

fun createScreenConditionsOverlayToolbar(
    context: Context,
    buttonModifier: (@Composable (OverlayMenuButton, performClick: () -> Unit) -> Modifier)? = null,
): ComposeOverlayMenuHost = createOverlayMenuLayout(
    context = context,
    buttons = listOf(
        OverlayMenuButton(R.id.btn_save, UiR.drawable.ic_back),
        OverlayMenuButton(R.id.btn_add, UiR.drawable.ic_add),
        OverlayMenuButton(R.id.btn_copy, UiR.drawable.ic_copy_small),
        OverlayMenuButton(OverlaysR.id.btn_hide_overlay, UiR.drawable.ic_visible_on),
        OverlayMenuButton(OverlaysR.id.btn_move, UiR.drawable.ic_move, UiR.string.content_desc_move_menu),
    ),
    buttonModifier = buttonModifier,
)

fun createActionsOverlayToolbar(
    context: Context,
    buttonModifier: (@Composable (OverlayMenuButton, performClick: () -> Unit) -> Modifier)? = null,
): ComposeOverlayMenuHost = createOverlayMenuLayout(
    context = context,
    buttons = listOf(
        OverlayMenuButton(R.id.btn_back, UiR.drawable.ic_back),
        OverlayMenuButton(R.id.btn_record, UiR.drawable.ic_gesture_record),
        OverlayMenuButton(R.id.btn_add_other, UiR.drawable.ic_add),
        OverlayMenuButton(R.id.btn_show_all_action_previews, UiR.drawable.ic_action_preview_all, R.string.content_desc_show_all_action_previews),
        OverlayMenuButton(OverlaysR.id.btn_hide_overlay, UiR.drawable.ic_visible_on),
        OverlayMenuButton(OverlaysR.id.btn_move, UiR.drawable.ic_move, UiR.string.content_desc_move_menu),
    ),
    buttonModifier = buttonModifier,
)

fun createColorCaptureOverlayToolbar(context: Context): ComposeOverlayMenuHost = createOverlayMenuLayout(
    context,
    listOf(
        OverlayMenuButton(R.id.btn_confirm, UiR.drawable.ic_color_validate, UiR.string.content_desc_confirm),
        OverlayMenuButton(R.id.btn_cancel, UiR.drawable.ic_cancel, UiR.string.content_desc_go_back),
        OverlayMenuButton(OverlaysR.id.btn_hide_overlay, UiR.drawable.ic_visible_on),
        OverlayMenuButton(OverlaysR.id.btn_move, UiR.drawable.ic_move, UiR.string.content_desc_move_menu),
    ),
)
