/*
 * Copyright (C) 2026 Kevin Buzeau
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

import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.DialogChoice
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.core.ui.R as UiR


/** Choices for the dumb action type selection dialog. */
sealed class ScreenConditionTypeChoice(
    title: Int,
    description: Int,
    iconId: Int?,
): DialogChoice(
    title = title,
    description = description,
    iconId = iconId,
) {
    data object OnColorDetected : ScreenConditionTypeChoice(
        R.string.item_color_condition_title,
        R.string.item_color_condition_desc,
        UiR.drawable.ic_color_condition,
    )
    data object OnImageDetected : ScreenConditionTypeChoice(
        R.string.item_image_condition_title,
        R.string.item_image_condition_desc,
        UiR.drawable.ic_image_condition,
    )
    data object OnNumberDetected : ScreenConditionTypeChoice(
        R.string.item_number_condition_title,
        R.string.item_number_condition_desc,
        UiR.drawable.ic_number_condition,
    )
    data object OnTextDetected : ScreenConditionTypeChoice(
        R.string.item_text_condition_title,
        R.string.item_text_condition_desc,
        UiR.drawable.ic_text_condition,
    )
}

fun allScreenConditionChoices() = listOf(
    ScreenConditionTypeChoice.OnColorDetected,
    ScreenConditionTypeChoice.OnImageDetected,
    ScreenConditionTypeChoice.OnNumberDetected,
    ScreenConditionTypeChoice.OnTextDetected,
)