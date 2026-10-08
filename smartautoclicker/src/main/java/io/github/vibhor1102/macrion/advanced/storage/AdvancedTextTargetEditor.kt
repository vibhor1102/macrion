/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

/** Adds owned text or updates it in place, retaining its stable Python key and list position. */
fun putAdvancedTextTarget(
    targets: List<AdvancedTextTarget>,
    target: AdvancedTextTarget,
): List<AdvancedTextTarget> {
    validateAdvancedTextTarget(target)
    val result = if (targets.any { it.id == target.id }) {
        targets.map { if (it.id == target.id) target else it }
    } else targets + target
    return result.also(AdvancedMacroFormat::validateTextTargets)
}
