/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Rect
import android.graphics.Point
import io.github.vibhor1102.macrion.advanced.storage.AdvancedReferenceLayout
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.core.detection.ImageMatchMethod
import org.json.JSONObject
import kotlin.math.roundToInt

internal data class ScreenImageSearchOptions(
    val target: String, val frameId: String?, val width: Int, val height: Int, val region: Rect,
    val similarity: Double, val colorTolerance: Double?, val limit: Int,
    val method: ImageMatchMethod = ImageMatchMethod.CCOEFF, val grayscale: Boolean = false,
    val threshold: Double = 0.0,
    val scaledWidth: Int = width, val scaledHeight: Int = height, val rotation: Double = 0.0,
)

internal data class ScreenTemplateGeometry(
    val width: Int, val height: Int, val layout: ScreenLayoutMapping,
    val scaledWidth: Int = width, val scaledHeight: Int = height, val rotation: Double = 0.0,
)

/** A template-only binary cutoff; zero disables it, positive fractions still activate it. */
internal fun resolveScreenImageThreshold(args: JSONObject): Double {
    if (!args.has("threshold")) return 0.0
    val value = args.get("threshold")
    require(value is Number && value.toDouble().isFinite() && value.toDouble() in 0.0..255.0) {
        "Template threshold must be a finite number from 0 to 255."
    }
    return value.toDouble()
}

/** Inspection and matching must use the same scaling, rounding and size limits. No pixels are captured here. */
internal fun resolveScreenTemplateGeometry(
    args: JSONObject, geometry: AdvancedImageGeometry?, bitmapWidth: Int, bitmapHeight: Int,
    frameWidth: Int, frameHeight: Int, defaults: AdvancedReferenceLayout? = null,
    rotationSize: ((Int, Int, Double) -> Point)? = null,
): ScreenTemplateGeometry {
    val rotation = if (!args.has("rotation")) 0.0 else {
        val value = args.get("rotation")
        require(value is Number && value.toDouble().isFinite()) { "Template rotation must be finite radians." }
        value.toDouble()
    }
    val rawScale = args.get("scale")
    require(rawScale is Number && rawScale.toDouble().isFinite()) { "Template scale must be a finite number." }
    val scale = rawScale.toDouble().also { require(it > 0) { "Template scale must be greater than 0." } }
    fun axis(key: String): Double {
        if (!args.has(key)) return scale
        val value = args.get(key)
        require(value is Number && value.toDouble().isFinite() && value.toDouble() > 0) {
            "$key must be a positive finite number."
        }
        return value.toDouble()
    }
    val scaleX = axis("scale_x")
    val scaleY = axis("scale_y")
    require(frameWidth > 0 && frameHeight > 0 && bitmapWidth > 0 && bitmapHeight > 0)
    val layout = resolveScreenLayout(args, frameWidth, frameHeight, defaults)
    val layoutScale = layout.scale(geometry?.frameWidth ?: frameWidth, geometry?.frameHeight ?: frameHeight)
    val width = bitmapWidth * layoutScale * scaleX
    val height = bitmapHeight * layoutScale * scaleY
    require(width.isFinite() && height.isFinite() && width >= 1 && height >= 1 &&
        (rotation != 0.0 || width <= frameWidth && height <= frameHeight) && width * height <= 4L * 1024 * 1024) {
        "The scaled image must fit inside the screen and the supported pixel budget."
    }
    val pixelWidth = width.roundToInt()
    val pixelHeight = height.roundToInt()
    require(pixelWidth.toLong() * pixelHeight <= 4L * 1024 * 1024) {
        "The rounded image exceeds the supported pixel budget."
    }
    val canvas = if (rotation == 0.0) Point(pixelWidth, pixelHeight) else
        checkNotNull(rotationSize) { "Rotated template inspection is unavailable" }(pixelWidth, pixelHeight, rotation)
    check(canvas.x > 0 && canvas.y > 0 && canvas.x.toLong() * canvas.y <= 4L * 1024 * 1024) {
        "The image engine returned invalid rotated template dimensions"
    }
    require(canvas.x <= frameWidth && canvas.y <= frameHeight) { "The rotated image must fit inside the captured screen." }
    return ScreenTemplateGeometry(canvas.x, canvas.y, layout, pixelWidth, pixelHeight, rotation)
}

/** New image API: uniform shorter-edge scaling, with explicit regions in actual raster pixels. */
internal fun resolveScreenImageSearch(
    args: JSONObject, geometry: AdvancedImageGeometry?, bitmapWidth: Int, bitmapHeight: Int,
    frameWidth: Int, frameHeight: Int, defaults: AdvancedReferenceLayout? = null,
    rotationSize: ((Int, Int, Double) -> Point)? = null,
): ScreenImageSearchOptions {
    require(args.keys().asSequence().toSet().let { keys ->
        setOf("target", "similarity", "scale", "color_tolerance", "limit").all { it in keys } &&
            keys.all { it in setOf("target", "similarity", "scale", "scale_x", "scale_y", "rotation", "color_tolerance", "limit", "frame", "region", "layout", "method", "grayscale", "mask", "threshold") }
    }) { "Unsupported image search options." }
    fun number(key: String): Double {
        val value = args.get(key)
        require(value is Number && value.toDouble().isFinite()) { "$key must be a finite number." }
        return value.toDouble()
    }
    val similarity = number("similarity").also { require(it > 0 && it <= 1) { "Similarity must be greater than 0 and at most 1." } }
    val color = if (args.isNull("color_tolerance")) null else number("color_tolerance").also {
        require(it in 0.0..100.0) { "Color tolerance must be from 0 to 100." }
    }
    val method = if (args.has("method")) ImageMatchMethod.fromKey(
        args.get("method") as? String ?: throw IllegalArgumentException("Image matching method must be a name"))
        else ImageMatchMethod.CCOEFF
    val grayscale = if (args.has("grayscale")) {
        args.get("grayscale") as? Boolean ?: throw IllegalArgumentException("Grayscale must be a boolean")
    } else false
    val rawLimit = args.get("limit")
    require(rawLimit is Int || rawLimit is Long) { "Image result limit must be a whole number." }
    val limit = (rawLimit as Number).toLong().also { require(it in 1..256) }.toInt()
    val target = args.get("target") as? String ?: error("An image search needs a target key.")
    val frame = if (args.has("frame")) (args.get("frame") as? String ?: error("Invalid Frame ID."))
        .also(RetainedScreenFrames::validateId) else null
    val size = resolveScreenTemplateGeometry(args, geometry, bitmapWidth, bitmapHeight, frameWidth, frameHeight, defaults, rotationSize)
    val referenceWidth = geometry?.frameWidth ?: frameWidth
    val referenceHeight = geometry?.frameHeight ?: frameHeight
    val region = if (args.has("region")) actualScreenRegion(args.get("region"), frameWidth, frameHeight)
        else size.layout.region(geometry?.searchArea?.let { Rect(it.left, it.top, it.right, it.bottom) }, referenceWidth, referenceHeight)
    // A valid region too small for this template is ordinary absence, handled before native matching.
    return ScreenImageSearchOptions(target, frame, size.width, size.height, region, similarity, color, limit, method, grayscale,
        resolveScreenImageThreshold(args), size.scaledWidth, size.scaledHeight, size.rotation)
}
