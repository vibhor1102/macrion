/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.ui.bindings.dropdown

/** Keeps the user's text alongside its unit, including incomplete or out-of-range input. */
data class DurationInput(val text: String, val unit: TimeUnitDropDownItem) {

    fun toMilliseconds(): Long? = text.toLongOrNull().toDurationMs(unit).takeIf { it >= 0 }

    /** Changing units only changes the displayed value. The model still holds the original milliseconds. */
    fun withUnit(nextUnit: TimeUnitDropDownItem, durationMs: Long?): DurationInput {
        if (unit == nextUnit) return this
        val nextText = if (durationMs != null && durationMs >= 0) nextUnit.formatDuration(durationMs) else text
        return DurationInput(nextText, nextUnit)
    }

    companion object {
        fun fromMilliseconds(durationMs: Long): DurationInput {
            val unit = durationMs.findAppropriateTimeUnit()
            return DurationInput(unit.formatDuration(durationMs), unit)
        }
    }
}
