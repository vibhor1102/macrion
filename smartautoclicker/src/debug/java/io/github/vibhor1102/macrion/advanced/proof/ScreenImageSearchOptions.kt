/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import org.json.JSONObject
import kotlin.math.min
import kotlin.math.roundToInt

internal data class ScreenImageSearchOptions(
    val target: String, val frameId: String?, val width: Int, val height: Int, val region: Rect,
    val similarity: Double, val colorTolerance: Double?, val limit: Int,
)

/** New image API: uniform shorter-edge scaling, with explicit regions in actual raster pixels. */
internal fun resolveScreenImageSearch(
    args: JSONObject, geometry: AdvancedImageGeometry?, bitmapWidth: Int, bitmapHeight: Int,
    frameWidth: Int, frameHeight: Int,
): ScreenImageSearchOptions {
    require(args.keys().asSequence().toSet().let { keys ->
        setOf("target", "similarity", "scale", "color_tolerance", "limit").all { it in keys } &&
            keys.all { it in setOf("target", "similarity", "scale", "color_tolerance", "limit", "frame", "region") }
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
    val referenceWidth = geometry?.frameWidth ?: frameWidth
    val referenceHeight = geometry?.frameHeight ?: frameHeight
    require((referenceWidth > referenceHeight) == (frameWidth > frameHeight) ||
        referenceWidth == referenceHeight || frameWidth == frameHeight) {
        "The target and current screen have different orientations; use a matching orientation."
    }
    val layoutScale = min(frameWidth, frameHeight).toDouble() / min(referenceWidth, referenceHeight)
    val width = bitmapWidth * layoutScale * scale
    val height = bitmapHeight * layoutScale * scale
    require(width.isFinite() && height.isFinite() && width >= 1 && height >= 1 &&
        width <= frameWidth && height <= frameHeight && width * height <= 4L * 1024 * 1024) {
        "The scaled image must fit inside the screen and the supported pixel budget."
    }
    val region = if (args.has("region")) {
        val bounds = args.get("region") as? JSONObject ?: error("Region must contain actual pixel bounds.")
        require(bounds.keys().asSequence().toSet() == setOf("left", "top", "right", "bottom"))
        fun edge(key: String): Int {
            val value = bounds.get(key)
            require(value is Int || value is Long) { "Region edges must be whole pixel indices." }
            val edge = (value as Number).toLong()
            require(edge in 0..Int.MAX_VALUE.toLong())
            return edge.toInt()
        }
        Rect(edge("left"), edge("top"), edge("right"), edge("bottom"))
    } else geometry?.searchArea?.let { saved ->
        val dx = (frameWidth - referenceWidth * layoutScale) / 2
        val dy = (frameHeight - referenceHeight * layoutScale) / 2
        Rect((saved.left * layoutScale + dx).roundToInt().coerceIn(0, frameWidth),
            (saved.top * layoutScale + dy).roundToInt().coerceIn(0, frameHeight),
            (saved.right * layoutScale + dx).roundToInt().coerceIn(0, frameWidth),
            (saved.bottom * layoutScale + dy).roundToInt().coerceIn(0, frameHeight))
    } ?: Rect(0, 0, frameWidth, frameHeight)
    require(region.left >= 0 && region.top >= 0 && region.right <= frameWidth && region.bottom <= frameHeight && !region.isEmpty) {
        "The image region must be inside the captured screen."
    }
    // A valid region too small for this template is ordinary absence, handled before native matching.
    return ScreenImageSearchOptions(target, frame, width.roundToInt(), height.roundToInt(), region, similarity, color, limit)
}
