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
package io.github.vibhor1102.macrion.feature.smart.config.ui.common.computerate

import androidx.annotation.StringRes
import io.github.vibhor1102.macrion.core.ui.bindings.dropdown.DropdownItem
import io.github.vibhor1102.macrion.feature.smart.config.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class ComputeRateLimitUiState(
    val isEnabled: Boolean,
    val value: Double,
    val maxValue: Double,
    val unit: ComputeRateUnitDropdownItem
)

sealed class ComputeRateUnitDropdownItem(@StringRes title: Int, internal val seconds: Double) : DropdownItem(title) {
    data object Minute : ComputeRateUnitDropdownItem(R.string.field_scenario_fps_dropdown_item_minute, 60.0)
    data object Second : ComputeRateUnitDropdownItem(R.string.field_scenario_fps_dropdown_item_second, 1.0)
}

fun allComputeRateUnitDropdownItems(): List<ComputeRateUnitDropdownItem> =
    listOf(ComputeRateUnitDropdownItem.Second, ComputeRateUnitDropdownItem.Minute)

const val FRAME_LIMIT_MIN_VALUE = 0.0
private const val FRAME_LIMIT_DEFAULT_VALUE = 60.0
private const val FRAME_LIMIT_MAX_VALUE = 1000.0

/** The editor displays the chosen unit and always saves rates per second. */
internal class ComputeRateEditor(initialRate: Double?) {
    private val selectedUnit = MutableStateFlow(initialRate?.let(::initialComputeRateUnit))
    val unit: StateFlow<ComputeRateUnitDropdownItem?> = selectedUnit

    private var lastEnabledRate = initialRate?.takeIf { it > 0.0 } ?: FRAME_LIMIT_DEFAULT_VALUE

    fun selectUnit(unit: ComputeRateUnitDropdownItem) {
        selectedUnit.value = unit
    }

    fun toggleRate(currentRate: Double): Double = if (currentRate == 0.0) lastEnabledRate else 0.0

    fun rateFromInput(value: Double): Double? {
        val rate = value / (unit.value ?: ComputeRateUnitDropdownItem.Second).seconds
        if (!rate.isFinite() || rate <= FRAME_LIMIT_MIN_VALUE || rate > FRAME_LIMIT_MAX_VALUE) return null
        lastEnabledRate = rate
        return rate
    }

    fun toUiState(currentRate: Double, userUnit: ComputeRateUnitDropdownItem? = unit.value): ComputeRateLimitUiState {
        val isEnabled = currentRate > 0.0
        val rate = if (isEnabled) currentRate else lastEnabledRate
        val displayUnit = userUnit ?: initialComputeRateUnit(rate)
        return ComputeRateLimitUiState(
            isEnabled = isEnabled,
            value = rate * displayUnit.seconds,
            maxValue = FRAME_LIMIT_MAX_VALUE * displayUnit.seconds,
            unit = displayUnit,
        )
    }
}

private fun initialComputeRateUnit(rate: Double): ComputeRateUnitDropdownItem =
    if (rate == 0.0 || rate >= 1.0) ComputeRateUnitDropdownItem.Second else ComputeRateUnitDropdownItem.Minute
