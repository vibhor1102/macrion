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
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.feature.smart.config.ui.action.changecounter.coordinateLabel
import androidx.annotation.DrawableRes
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.formatters.toNaturalDisplayString
import io.github.vibhor1102.macrion.core.ui.R as UiR


@DrawableRes
internal fun getChangeCounterIconRes(): Int =
    UiR.drawable.ic_change_counter

internal fun ChangeCounter.getDescription(context: Context, inError: Boolean): String =
    if (inError) context.getString(R.string.item_change_counter_details_error)
    else context.getString(
        R.string.item_change_counter_details,
        counterName.trim(),
        when (operation) {
            ChangeCounter.OperationType.ADD -> "+"
            ChangeCounter.OperationType.MINUS -> "-"
            ChangeCounter.OperationType.SET -> "="
        },
        (operationValue as? CounterOperationValue.ConditionPosition)?.let { context.getString(it.coordinate.coordinateLabel()) }
            ?: operationValue.toNaturalDisplayString(),
    )
