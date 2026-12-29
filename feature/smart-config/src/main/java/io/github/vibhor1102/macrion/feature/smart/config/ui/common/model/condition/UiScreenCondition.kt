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
package io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.condition

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes

import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.IN_AREA
import io.github.vibhor1102.macrion.core.domain.model.WHOLE_SCREEN
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.core.ui.R as UiR


data class UiScreenCondition(
    override val condition: ScreenCondition,
    override val name: String,
    override val haveError: Boolean,
    @field:DrawableRes val shouldBeVisibleIconRes: Int,
    @field:StringRes val shouldBeVisibleTextRes: Int,
    @field:DrawableRes val detectionTypeIconRes: Int,
    @field:DrawableRes override val iconRes: Int,
    val thresholdText: String,
) : UiCondition()

fun ScreenCondition.toUiScreenCondition(context: Context, shortThreshold: Boolean, inError: Boolean): UiScreenCondition {
    val conditionIcon = getIconRes()
    val detectionTypeIcon = getDetectionTypeIconRes()
    return UiScreenCondition(
        condition = this,
        name = name,
        shouldBeVisibleIconRes = getShouldBeDetectedIconRes(),
        shouldBeVisibleTextRes = getShouldBeDetectedTextRes(),
        detectionTypeIconRes = detectionTypeIcon ?: conditionIcon,
        thresholdText = if (shortThreshold) getShortThresholdText(context) else getThresholdText(context),
        iconRes = conditionIcon,
        haveError = inError || detectionTypeIcon == null,
    )
}

@DrawableRes
private fun ScreenCondition.getShouldBeDetectedIconRes(): Int =
    if (shouldBeDetected) UiR.drawable.ic_confirm else UiR.drawable.ic_cancel

@StringRes
private fun ScreenCondition.getShouldBeDetectedTextRes(): Int =
    if (shouldBeDetected) R.string.item_image_condition_visible else R.string.item_image_condition_not_visible

private fun ScreenCondition.getShortThresholdText(context: Context): String =
    context.getString(
        R.string.item_image_condition_desc_threshold,
        threshold,
    )

private fun ScreenCondition.getThresholdText(context: Context): String =
    context.getString(
        R.string.item_image_condition_desc_complete_threshold,
        threshold,
    )

@DrawableRes
private fun ScreenCondition.getDetectionTypeIconRes(): Int? =
    when (this) {
        is ScreenCondition.Color -> UiR.drawable.ic_detect_in_area

        is ScreenCondition.Image -> when (detectionType) {
            EXACT -> UiR.drawable.ic_detect_exact
            WHOLE_SCREEN -> UiR.drawable.ic_detect_whole_screen
            IN_AREA -> UiR.drawable.ic_detect_in_area
            else -> null
        }

        is ScreenCondition.Text -> UiR.drawable.ic_text_condition
        is ScreenCondition.Number -> UiR.drawable.ic_number_condition
    }
