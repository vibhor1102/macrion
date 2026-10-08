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
    val geometry = targets.firstOrNull { it.id == id }?.geometry
    return updateAdvancedImageTarget(targets, id, name, thresholdText, geometry)
}

/** An explicit geometry edit retains the stable key and owned bytes, including a full-frame search. */
fun updateAdvancedImageTarget(
    targets: List<AdvancedImageTarget>,
    id: String,
    name: String,
    thresholdText: String,
    geometry: AdvancedImageGeometry?,
): List<AdvancedImageTarget> {
    require(targets.any { it.id == id }) { "The image target to edit no longer exists" }
    val text = thresholdText.trim()
    val threshold = text.takeIf { Regex("[+-]?[0-9]+").matches(it) }?.toIntOrNull()
    require(threshold != null && threshold in AdvancedImageTarget.MIN_THRESHOLD..AdvancedImageTarget.MAX_THRESHOLD) {
        "Enter a whole-number threshold between ${AdvancedImageTarget.MIN_THRESHOLD} and ${AdvancedImageTarget.MAX_THRESHOLD}"
    }
    return targets.map { target ->
        if (target.id == id) target.copy(name = name, threshold = threshold, geometry = geometry) else target
    }.also(AdvancedMacroFormat::validateImageTargets)
}

/**
 * Adds a captured target or replaces its asset in place, keeping the author's stable Python key.
 * The capture boundary verifies that the decoded image dimensions equal the recorded crop.
 */
fun putAdvancedCapturedImageTarget(
    targets: List<AdvancedImageTarget>,
    id: String,
    name: String,
    encodedImage: ByteArray,
    geometry: AdvancedImageGeometry,
    threshold: Int = targets.firstOrNull { it.id == id }?.threshold ?: AdvancedImageTarget.DEFAULT_THRESHOLD,
): List<AdvancedImageTarget> {
    val captured = AdvancedImageTarget(id, name, encodedImage.copyOf(), threshold, geometry)
    val result = if (targets.any { it.id == id }) {
        targets.map { if (it.id == id) captured else it }
    } else targets + captured
    return result.also(AdvancedMacroFormat::validateImageTargets)
}
