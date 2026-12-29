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
package io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action

import android.content.Context
import androidx.annotation.DrawableRes
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.ui.utils.formatDuration
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.core.ui.R as UiR


@DrawableRes
internal fun getClickIconRes(): Int =
    UiR.drawable.ic_click

internal fun Click.getDescription(context: Context, parent: Event?, inError: Boolean): String {
    if (inError) return context.getString(UiR.string.item_error_action_invalid_generic)

    if (positionCounters != null) return context.getString(R.string.coordinate_counters_title) +
        " (${positionCounters?.names().orEmpty().joinToString()})"
    if (positionType == Click.PositionType.ON_DETECTED_CONDITION) {
        val condition = parent?.conditions?.find { it.id == clickOnConditionId }
        return if (condition != null) {
            context.getString(
                R.string.item_click_details_on_condition,
                formatDuration(pressDuration ?: 1),
                condition.name,
            )
        } else {
            context.getString(
                R.string.item_click_details_on_condition_unknown,
                formatDuration(pressDuration ?: 1),
            )
        }
    }

    return context.getString(
        R.string.item_click_details_at_position,
        formatDuration(pressDuration ?: 1),
    )
}