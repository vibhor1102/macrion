/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

/** Adds an owned color or updates it in place, retaining its stable Python key and list position. */
fun putAdvancedColorTarget(
    targets: List<AdvancedColorTarget>,
    target: AdvancedColorTarget,
): List<AdvancedColorTarget> {
    validateAdvancedColorTarget(target)
    val result = if (targets.any { it.id == target.id }) {
        targets.map { if (it.id == target.id) target else it }
    } else targets + target
    return result.also(AdvancedMacroFormat::validateColorTargets)
}
