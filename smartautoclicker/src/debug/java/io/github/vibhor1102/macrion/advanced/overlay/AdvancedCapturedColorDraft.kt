/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.graphics.Bitmap
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.advanced.storage.putAdvancedColorTarget

/** Merge only the sampled target into the latest draft, without encoding or retaining its crop. */
internal fun AdvancedMacroDraft.withCapturedColorTarget(
    id: String,
    name: String,
    bitmap: Bitmap,
    frameWidth: Int,
    frameHeight: Int,
    area: AdvancedScreenRect,
): AdvancedMacroDraft {
    require(imageTargets.none { it.id == id }) { "This key already belongs to an image target." }
    require(bitmap.width == area.width && bitmap.height == area.height) {
        "The selected color dimensions do not match its capture area."
    }
    val target = AdvancedColorTarget(
        id = id, name = name, rgb = capturedColorRgb(bitmap),
        frameWidth = frameWidth, frameHeight = frameHeight, area = area,
        threshold = colorTargets.find { it.id == id }?.threshold ?: AdvancedColorTarget.DEFAULT_THRESHOLD,
    )
    return copy(colorTargets = putAdvancedColorTarget(colorTargets, target))
}
