/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import org.json.JSONObject
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.floor
import kotlin.math.ceil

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
    val layout = resolveImageLayout(args, frameWidth, frameHeight)
    val viewport = layout.viewport
    val referenceWidth = geometry?.frameWidth ?: frameWidth
    val referenceHeight = geometry?.frameHeight ?: frameHeight
    require((referenceWidth > referenceHeight) == (viewport.width() > viewport.height()) ||
        referenceWidth == referenceHeight || viewport.width() == viewport.height()) {
        "The target and current screen have different orientations; use a matching orientation."
    }
    val layoutScale = if (layout.fit) min(viewport.width().toDouble() / referenceWidth, viewport.height().toDouble() / referenceHeight)
        else min(viewport.width(), viewport.height()).toDouble() / min(referenceWidth, referenceHeight)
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
        val dx = viewport.left + (viewport.width() - referenceWidth * layoutScale) * layout.anchorX
        val dy = viewport.top + (viewport.height() - referenceHeight * layoutScale) * layout.anchorY
        Rect(floor(saved.left * layoutScale + dx).toInt().coerceIn(viewport.left, viewport.right),
            floor(saved.top * layoutScale + dy).toInt().coerceIn(viewport.top, viewport.bottom),
            ceil(saved.right * layoutScale + dx).toInt().coerceIn(viewport.left, viewport.right),
            ceil(saved.bottom * layoutScale + dy).toInt().coerceIn(viewport.top, viewport.bottom))
    } ?: Rect(viewport)
    require(region.left >= 0 && region.top >= 0 && region.right <= frameWidth && region.bottom <= frameHeight && !region.isEmpty) {
        "The image region must be inside the captured screen."
    }
    // A valid region too small for this template is ordinary absence, handled before native matching.
    return ScreenImageSearchOptions(target, frame, width.roundToInt(), height.roundToInt(), region, similarity, color, limit)
}

private data class ImageLayout(val fit: Boolean, val anchorX: Double, val anchorY: Double, val viewport: Rect)

private fun resolveImageLayout(args: JSONObject, width: Int, height: Int): ImageLayout {
    if (!args.has("layout")) return ImageLayout(false, 0.5, 0.5, Rect(0, 0, width, height))
    val value = args.get("layout") as? JSONObject ?: error("Invalid image layout")
    require(value.keys().asSequence().toSet() == setOf("policy", "anchor", "deviceWidth", "deviceHeight", "viewport")) {
        "Invalid image layout fields"
    }
    fun integer(obj: JSONObject, key: String): Int {
        val raw = obj.get(key)
        require(raw is Int || raw is Long) { "Layout $key must be a whole pixel value" }
        val number = (raw as Number).toLong()
        require(number in 0..Int.MAX_VALUE.toLong())
        return number.toInt()
    }
    require(integer(value, "deviceWidth") == width && integer(value, "deviceHeight") == height) {
        "This Layout was created for different screen dimensions"
    }
    val policy = value.get("policy") as? String ?: error("Invalid image layout policy")
    require(policy in setOf("shorter_edge", "fit"))
    val anchors = mapOf("top_left" to (0.0 to 0.0), "top" to (0.5 to 0.0), "top_right" to (1.0 to 0.0),
        "left" to (0.0 to 0.5), "center" to (0.5 to 0.5), "right" to (1.0 to 0.5),
        "bottom_left" to (0.0 to 1.0), "bottom" to (0.5 to 1.0), "bottom_right" to (1.0 to 1.0))
    val anchor = value.get("anchor") as? String ?: error("Invalid image layout anchor")
    val factors = requireNotNull(anchors[anchor]) { "Invalid image layout anchor" }
    val bounds = value.get("viewport") as? JSONObject ?: error("Invalid image viewport")
    require(bounds.keys().asSequence().toSet() == setOf("left", "top", "right", "bottom"))
    val viewport = Rect(integer(bounds, "left"), integer(bounds, "top"), integer(bounds, "right"), integer(bounds, "bottom"))
    require(!viewport.isEmpty && viewport.right <= width && viewport.bottom <= height) { "Invalid image viewport" }
    return ImageLayout(policy == "fit", factors.first, factors.second, viewport)
}
