/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedImageGeometry
import org.json.JSONObject

/** Fully resolved before the host acquires a frame or enters the image engine. */
internal data class ScreenProofImageSearch(
    val templateWidth: Int,
    val templateHeight: Int,
    val area: Rect,
)

/**
 * Captured targets keep their crop's natural size. Older diagnostic assets retain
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
): ScreenProofImageSearch {
    require(frameWidth > 0 && frameHeight > 0 && bitmapWidth > 0 && bitmapHeight > 0) {
        "Image search dimensions must be positive."
    }
    val templateWidth: Int
    val templateHeight: Int
    val defaultArea: Rect
    if (geometry == null) {
        templateWidth = legacyArea.width()
        templateHeight = legacyArea.height()
        defaultArea = Rect(legacyArea)
    } else {
        validateAdvancedImageGeometry(geometry)
        require(geometry.frameWidth == frameWidth && geometry.frameHeight == frameHeight) {
            "The image target was captured at a different display size; capture it again."
        }
        val captureArea = geometry.captureArea.toScreenProofRect()
        require(bitmapWidth == captureArea.width() && bitmapHeight == captureArea.height()) {
            "The image asset dimensions do not match its captured area."
        }
        templateWidth = bitmapWidth
        templateHeight = bitmapHeight
        defaultArea = geometry.searchArea?.toScreenProofRect() ?: Rect(0, 0, frameWidth, frameHeight)
    }
    val searchArea = if (arguments.has("region")) screenProofImageRegion(arguments.get("region")) else defaultArea
    validateScreenProofImageArea(searchArea, frameWidth, frameHeight)
    require(templateWidth > 0 && templateHeight > 0 &&
        searchArea.width() >= templateWidth && searchArea.height() >= templateHeight
    ) { "The image search region must fit the complete image target." }
    return ScreenProofImageSearch(templateWidth, templateHeight, searchArea)
}

/** Strict integer wire values avoid coercing malformed author options into another region. */
private fun screenProofImageRegion(value: Any): Rect {
    val region = value as? JSONObject ?: throw IllegalArgumentException("An image search region must be an object.")
    require(region.keys().asSequence().toSet() == setOf("left", "top", "right", "bottom")) {
        "An image search region needs exactly left, top, right and bottom."
    }
    fun coordinate(key: String): Int {
        val raw = region.get(key)
        require(raw is Int || raw is Long) { "Image search coordinates must be whole numbers." }
        val number = (raw as Number).toLong()
        require(number in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
            "Image search coordinates are outside the supported range."
        }
        return number.toInt()
    }
    return Rect(coordinate("left"), coordinate("top"), coordinate("right"), coordinate("bottom"))
}

private fun validateScreenProofImageArea(area: Rect, frameWidth: Int, frameHeight: Int) {
    require(area.left >= 0 && area.top >= 0 && area.right <= frameWidth && area.bottom <= frameHeight &&
        area.left < area.right && area.top < area.bottom
    ) { "The image search or capture region must be a positive rectangle inside the captured display." }
}

private fun AdvancedScreenRect.toScreenProofRect(): Rect = Rect(left, top, right, bottom)
