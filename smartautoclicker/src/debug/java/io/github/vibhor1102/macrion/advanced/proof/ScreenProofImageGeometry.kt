/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedReferenceLayout
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedImageGeometry
import org.json.JSONObject
import kotlin.math.roundToInt

/** Fully resolved before the host acquires a frame or enters the image engine. */
internal data class ScreenProofImageSearch(
    val templateWidth: Int,
    val templateHeight: Int,
    val area: Rect,
)

/**
 * Captured targets adapt their crop and default search region together. Diagnostic assets retain
 * their original stretch-to-proof-area behavior until they are captured again.
 */
internal fun resolveScreenProofImageSearch(
    arguments: JSONObject,
    geometry: AdvancedImageGeometry?,
    frameWidth: Int,
    frameHeight: Int,
    bitmapWidth: Int,
    bitmapHeight: Int,
    legacyArea: Rect,
    defaults: AdvancedReferenceLayout? = null,
): ScreenProofImageSearch {
    require(frameWidth > 0 && frameHeight > 0 && bitmapWidth > 0 && bitmapHeight > 0) {
        "Image search dimensions must be positive."
    }
    val layout = resolveScreenLayout(arguments, frameWidth, frameHeight, defaults)
    val templateWidth: Int
    val templateHeight: Int
    val defaultArea: Rect
    if (geometry == null) {
        templateWidth = legacyArea.width()
        templateHeight = legacyArea.height()
        defaultArea = Rect(legacyArea)
    } else {
        validateAdvancedImageGeometry(geometry)
        val captureArea = geometry.captureArea.toScreenProofRect()
        require(bitmapWidth == captureArea.width() && bitmapHeight == captureArea.height()) {
            "The image asset dimensions do not match its captured area."
        }
        val scale = layout.scale(geometry.frameWidth, geometry.frameHeight)
        val width = bitmapWidth * scale
        val height = bitmapHeight * scale
        require(width >= 1 && height >= 1 && width <= frameWidth && height <= frameHeight && width * height <= 4L * 1024 * 1024) {
            "The scaled image must fit inside the screen and the supported pixel budget."
        }
        templateWidth = width.roundToInt()
        templateHeight = height.roundToInt()
        defaultArea = if (arguments.has("region")) Rect(layout.viewport)
            else layout.region(geometry.searchArea?.toScreenProofRect(), geometry.frameWidth, geometry.frameHeight)
    }
    val searchArea = if (arguments.has("region")) actualScreenRegion(arguments.get("region"), frameWidth, frameHeight) else defaultArea
    validateScreenProofImageArea(searchArea, frameWidth, frameHeight)
    require(templateWidth > 0 && templateHeight > 0 &&
        searchArea.width() >= templateWidth && searchArea.height() >= templateHeight
    ) { "The image search region must fit the complete image target." }
    return ScreenProofImageSearch(templateWidth, templateHeight, searchArea)
}

private fun validateScreenProofImageArea(area: Rect, frameWidth: Int, frameHeight: Int) {
    require(area.left >= 0 && area.top >= 0 && area.right <= frameWidth && area.bottom <= frameHeight &&
        area.left < area.right && area.top < area.bottom
    ) { "The image search or capture region must be a positive rectangle inside the captured display." }
}

private fun AdvancedScreenRect.toScreenProofRect(): Rect = Rect(left, top, right, bottom)
