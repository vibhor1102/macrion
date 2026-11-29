package io.github.vibhor1102.macrion.core.ui.bindings.dropdown

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

import io.github.vibhor1102.macrion.core.ui.R

open class DropdownItem(
    @field:StringRes val title: Int,
    @field:StringRes val helperText: Int? = null,
    @field:DrawableRes val icon: Int? = null,
)

sealed class TimeUnitDropDownItem(@StringRes title: Int, internal val millisecondsPerUnit: Long) : DropdownItem(title) {
    data object Milliseconds : TimeUnitDropDownItem(R.string.dropdown_label_time_unit_ms, 1)
    data object Seconds : TimeUnitDropDownItem(R.string.dropdown_label_time_unit_s, 1.seconds.inWholeMilliseconds)
    data object Minutes : TimeUnitDropDownItem(R.string.dropdown_label_time_unit_min, 1.minutes.inWholeMilliseconds)
    data object Hours : TimeUnitDropDownItem(R.string.dropdown_label_time_unit_h, 1.hours.inWholeMilliseconds)
}

val timeUnitDropdownItems: List<TimeUnitDropDownItem>
    get() = listOf(
        TimeUnitDropDownItem.Milliseconds,
        TimeUnitDropDownItem.Seconds,
        TimeUnitDropDownItem.Minutes,
        TimeUnitDropDownItem.Hours,
    )

fun Long?.toDurationMs(unit: TimeUnitDropDownItem): Long {
    if (this == null) return -1
    return try {
        Math.multiplyExact(this, unit.millisecondsPerUnit)
    } catch (overflow: ArithmeticException) {
        -1
    }
}

fun Long?.findAppropriateTimeUnit(): TimeUnitDropDownItem =
    when {
        this == null || this <= 0L -> TimeUnitDropDownItem.Milliseconds
        this % TimeUnitDropDownItem.Hours.millisecondsPerUnit == 0L -> TimeUnitDropDownItem.Hours
        this % TimeUnitDropDownItem.Minutes.millisecondsPerUnit == 0L -> TimeUnitDropDownItem.Minutes
        this % TimeUnitDropDownItem.Seconds.millisecondsPerUnit == 0L -> TimeUnitDropDownItem.Seconds
        else -> TimeUnitDropDownItem.Milliseconds
    }

fun TimeUnitDropDownItem.formatDuration(durationMs: Long): String =
    (durationMs / millisecondsPerUnit).toString()
