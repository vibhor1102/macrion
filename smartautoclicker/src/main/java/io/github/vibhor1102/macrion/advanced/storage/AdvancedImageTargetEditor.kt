/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

/** Target edits retain the stable Python key and the existing owned image bytes. */
fun updateAdvancedImageTarget(
    targets: List<AdvancedImageTarget>,
    id: String,
    name: String,
    thresholdText: String,
): List<AdvancedImageTarget> {
    require(targets.any { it.id == id }) { "The image target to edit no longer exists" }
    val text = thresholdText.trim()
    val threshold = text.takeIf { Regex("[+-]?[0-9]+").matches(it) }?.toIntOrNull()
    require(threshold != null && threshold in AdvancedImageTarget.MIN_THRESHOLD..AdvancedImageTarget.MAX_THRESHOLD) {
        "Enter a whole-number threshold between ${AdvancedImageTarget.MIN_THRESHOLD} and ${AdvancedImageTarget.MAX_THRESHOLD}"
    }
    return targets.map { target ->
        if (target.id == id) target.copy(name = name, threshold = threshold) else target
    }.also(AdvancedMacroFormat::validateImageTargets)
}
