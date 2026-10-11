/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.storage

import io.github.vibhor1102.macrion.core.detection.NumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import kotlin.math.abs

/** A numeric screen observation and comparison, owned by this macro's fixed run snapshot. */
data class AdvancedNumberTarget(
    val id: String,
    val name: String,
    val frameWidth: Int,
    val frameHeight: Int,
    val area: AdvancedScreenRect,
    val comparison: ComparisonOperation = ComparisonOperation.GREATER_OR_EQUALS,
    val value: Double = 0.0,
    val numberFormat: NumberFormatType = NumberFormatType.AUTO,
    /** Minimum OCR confidence, rather than the image matcher's allowed error. */
    val minConfidence: Int = 80,
) {
    fun accepts(number: Double): Boolean = number.isFinite() && when (comparison) {
        ComparisonOperation.GREATER -> number > value
        ComparisonOperation.GREATER_OR_EQUALS -> number >= value
        ComparisonOperation.EQUALS -> abs(number - value) < 1e-9
        ComparisonOperation.LOWER_OR_EQUALS -> number <= value
        ComparisonOperation.LOWER -> number < value
    }
}

fun validateAdvancedNumberTarget(target: AdvancedNumberTarget) {
    AdvancedMacroFormat.validateKey(target.id)
    require(target.name.isNotBlank() && target.name.length <= 160) { "Invalid number target name" }
    require(target.value.isFinite()) { "Enter a finite comparison value" }
    require(target.minConfidence in 0..100) { "Minimum OCR confidence must be from 0 to 100 percent" }
    require(target.frameWidth > 0 && target.frameHeight > 0) { "Number reference dimensions must be positive" }
    val area = target.area
    require(area.left >= 0 && area.top >= 0 && area.right <= target.frameWidth &&
        area.bottom <= target.frameHeight && area.left < area.right && area.top < area.bottom) {
        "Select a nonempty number region inside the reference screen"
    }
}

fun putAdvancedNumberTarget(targets: List<AdvancedNumberTarget>, target: AdvancedNumberTarget): List<AdvancedNumberTarget> {
    validateAdvancedNumberTarget(target)
    return (if (targets.any { it.id == target.id }) targets.map { if (it.id == target.id) target else it }
        else targets + target).also(AdvancedMacroFormat::validateNumberTargets)
}
