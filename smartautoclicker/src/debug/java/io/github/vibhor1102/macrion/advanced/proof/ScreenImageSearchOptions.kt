/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedReferenceLayout
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import org.json.JSONObject
import kotlin.math.roundToInt

internal data class ScreenImageSearchOptions(
    val target: String, val frameId: String?, val width: Int, val height: Int, val region: Rect,
    val similarity: Double, val colorTolerance: Double?, val limit: Int,
)

/** New image API: uniform shorter-edge scaling, with explicit regions in actual raster pixels. */
internal fun resolveScreenImageSearch(
    args: JSONObject, geometry: AdvancedImageGeometry?, bitmapWidth: Int, bitmapHeight: Int,
    frameWidth: Int, frameHeight: Int, defaults: AdvancedReferenceLayout? = null,
): ScreenImageSearchOptions {
    require(args.keys().asSequence().toSet().let { keys ->
        setOf("target", "similarity", "scale", "color_tolerance", "limit").all { it in keys } &&
            keys.all { it in setOf("target", "similarity", "scale", "color_tolerance", "limit", "frame", "region", "layout") }
    }) { "Unsupported image search options." }
    fun number(key: String): Double {
        val value = args.get(key)
        require(value is Number && value.toDouble().isFinite()) { "$key must be a finite number." }
        return value.toDouble()
    }
    val similarity = number("similarity").also { require(it > 0 && it <= 1) { "Similarity must be greater than 0 and at most 1." } }
    val scale = number("scale").also { require(it > 0 && it <= 16) { "Template scale must be greater than 0 and at most 16." } }
    val color = if (args.isNull("color_tolerance")) null else number("color_tolerance").also {
        require(it in 0.0..100.0) { "Color tolerance must be from 0 to 100." }
    }
    val rawLimit = args.get("limit")
    require(rawLimit is Int || rawLimit is Long) { "Image result limit must be a whole number." }
    val limit = (rawLimit as Number).toLong().also { require(it in 1..256) }.toInt()
    val target = args.get("target") as? String ?: error("An image search needs a target key.")
    val frame = if (args.has("frame")) (args.get("frame") as? String ?: error("Invalid Frame ID."))
        .also(RetainedScreenFrames::validateId) else null
    require(frameWidth > 0 && frameHeight > 0 && bitmapWidth > 0 && bitmapHeight > 0)
    val layout = resolveScreenLayout(args, frameWidth, frameHeight, defaults)
    val referenceWidth = geometry?.frameWidth ?: frameWidth
    val referenceHeight = geometry?.frameHeight ?: frameHeight
    val layoutScale = layout.scale(referenceWidth, referenceHeight)
    val width = bitmapWidth * layoutScale * scale
    val height = bitmapHeight * layoutScale * scale
    require(width.isFinite() && height.isFinite() && width >= 1 && height >= 1 &&
        width <= frameWidth && height <= frameHeight && width * height <= 4L * 1024 * 1024) {
        "The scaled image must fit inside the screen and the supported pixel budget."
    }
    val region = if (args.has("region")) actualScreenRegion(args.get("region"), frameWidth, frameHeight)
        else layout.region(geometry?.searchArea?.let { Rect(it.left, it.top, it.right, it.bottom) }, referenceWidth, referenceHeight)
    // A valid region too small for this template is ordinary absence, handled before native matching.
    return ScreenImageSearchOptions(target, frame, width.roundToInt(), height.roundToInt(), region, similarity, color, limit)
}
