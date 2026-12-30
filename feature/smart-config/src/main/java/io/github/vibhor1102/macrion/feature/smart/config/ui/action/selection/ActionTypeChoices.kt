/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.selection

import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.DialogChoice
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action.getChangeCounterIconRes
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action.getClickIconRes
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action.getIntentIconRes
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action.getNotificationIconRes
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action.getPauseIconRes
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action.getSetTextIconRes
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action.getSwipeIconRes
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action.getSystemActionIconRes
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action.getToggleEventIconRes
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action.getExternalActionIconRes
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action.getPlaySoundIconRes
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action.getCaptureScreenshotIconRes
import io.github.vibhor1102.macrion.core.ui.R as UiR


/** Choices for the action type selection dialog. */
sealed class ActionTypeChoice(
    title: Int,
    description: Int,
    iconId: Int?,
): DialogChoice(
    title = title,
    description = description,
    iconId = iconId,
    disabledIconId = UiR.drawable.ic_pro_small,
) {
    /** Copy Action choice. */
    data object Copy : ActionTypeChoice(
        R.string.item_copy_title,
        R.string.item_copy_desc,
        UiR.drawable.ic_copy,
    )
    /** Click Action choice. */
    data object Click : ActionTypeChoice(
        R.string.item_click_title,
        R.string.item_click_desc,
        getClickIconRes(),
    )
    /** Swipe Action choice. */
    data object Swipe : ActionTypeChoice(
        R.string.item_swipe_title,
        R.string.item_swipe_desc,
        getSwipeIconRes(),
    )
    /** Multi-touch action choice. */
    data object Zoom : ActionTypeChoice(
        R.string.item_zoom_title,
        R.string.item_zoom_desc,
        io.github.vibhor1102.macrion.core.ui.R.drawable.ic_simultaneous_touch,
    )
    /** Pause Action choice. */
    data object Pause : ActionTypeChoice(
        R.string.item_pause_title,
        R.string.item_pause_desc,
        getPauseIconRes(),
    )
    /** Intent Action choice. */
    data object Intent : ActionTypeChoice(
        R.string.item_intent_title,
        R.string.item_intent_desc,
        getIntentIconRes(),
    )
    /** Toggle Event Action choice. */
    data object ToggleEvent : ActionTypeChoice(
        R.string.item_toggle_event_title,
        R.string.item_toggle_event_desc,
        getToggleEventIconRes(),
    )

    /** Change counter Action choice. */
    data object ChangeCounter : ActionTypeChoice(
        R.string.item_change_counter_title,
        R.string.item_change_counter_desc,
        getChangeCounterIconRes(),
    )

    /** External Action choice. */
    data object ExternalAction : ActionTypeChoice(
        R.string.item_external_action_title,
        R.string.item_external_action_desc,
        getExternalActionIconRes(),
    )

    /** Notification Action choice. */
    data object Notification : ActionTypeChoice(
        R.string.item_notification_title,
        R.string.item_notification_desc,
        getNotificationIconRes(),
    )

    /** System Action choice (back, home...). */
    data object System : ActionTypeChoice(
        R.string.item_system_action_title,
        R.string.item_system_action_desc,
        getSystemActionIconRes(),
    )

    /** System Action choice (back, home...). */
    data object SetText : ActionTypeChoice(
        R.string.item_set_text_title,
        R.string.item_set_text_desc,
        getSetTextIconRes(),
    )

    /** Play sound Action choice. */
    data object PlaySound : ActionTypeChoice(
        R.string.item_play_sound_title,
        R.string.item_play_sound_desc,
        getPlaySoundIconRes(),
    )

    /** Capture screenshot Action choice. */
    data object CaptureScreenshot : ActionTypeChoice(
        R.string.item_capture_screenshot_title,
        R.string.item_capture_screenshot_desc,
        getCaptureScreenshotIconRes(),
    )
}
