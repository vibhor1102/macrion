/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Rect
import android.graphics.PointF
import io.github.vibhor1102.macrion.advanced.storage.AdvancedReferenceLayout
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import org.json.JSONObject

/** Shared mapping for every saved screen target; explicit regions remain actual pixels. */
internal data class ScreenLayoutMapping(val fit: Boolean, val anchorX: Double, val anchorY: Double, val viewport: Rect) {
    /** Keep fractional curve controls; rounding every node changes the recorded path. */
    fun point(x: Double, y: Double, referenceWidth: Int, referenceHeight: Int): PointF {
        require(x.isFinite() && y.isFinite() && x >= 0 && y >= 0 && x < referenceWidth && y < referenceHeight) {
            "Recorded gesture is outside its reference display"
        }
        val scale = scale(referenceWidth, referenceHeight)
        val mappedX = viewport.left + (viewport.width() - referenceWidth * scale) * anchorX + x * scale
        val mappedY = viewport.top + (viewport.height() - referenceHeight * scale) * anchorY + y * scale
        require(mappedX >= viewport.left && mappedX < viewport.right && mappedY >= viewport.top && mappedY < viewport.bottom) {
            "Recorded gesture is outside the current viewport; use an anchor or fit layout."
        }
        return PointF(mappedX.toFloat().coerceAtMost(Math.nextDown(viewport.right.toFloat())),
            mappedY.toFloat().coerceAtMost(Math.nextDown(viewport.bottom.toFloat())))
    }

    fun scale(referenceWidth: Int, referenceHeight: Int): Double {
        require(referenceWidth > 0 && referenceHeight > 0)
        require((referenceWidth > referenceHeight) == (viewport.width() > viewport.height()) ||
            referenceWidth == referenceHeight || viewport.width() == viewport.height()) {
            "The target and current screen have different orientations; use a matching orientation."
        }
        return if (fit) min(viewport.width().toDouble() / referenceWidth, viewport.height().toDouble() / referenceHeight)
            else min(viewport.width(), viewport.height()).toDouble() / min(referenceWidth, referenceHeight)
    }

    fun region(saved: Rect?, referenceWidth: Int, referenceHeight: Int): Rect {
        val scale = scale(referenceWidth, referenceHeight)
        if (saved == null) return Rect(viewport)
        val dx = viewport.left + (viewport.width() - referenceWidth * scale) * anchorX
        val dy = viewport.top + (viewport.height() - referenceHeight * scale) * anchorY
        return Rect(floor(saved.left * scale + dx).toInt().coerceIn(viewport.left, viewport.right),
            floor(saved.top * scale + dy).toInt().coerceIn(viewport.top, viewport.bottom),
            ceil(saved.right * scale + dx).toInt().coerceIn(viewport.left, viewport.right),
            ceil(saved.bottom * scale + dy).toInt().coerceIn(viewport.top, viewport.bottom)).also {
            require(!it.isEmpty) { "The saved search region is outside the current viewport; use an anchor or fit layout." }
        }
    }
}

internal fun actualScreenRegion(value: Any, width: Int, height: Int): Rect {
    val bounds = value as? JSONObject ?: throw IllegalArgumentException("Region must contain actual pixel bounds.")
    require(bounds.keys().asSequence().toSet() == setOf("left", "top", "right", "bottom"))
    return Rect(screenLayoutInteger(bounds, "left"), screenLayoutInteger(bounds, "top"),
        screenLayoutInteger(bounds, "right"), screenLayoutInteger(bounds, "bottom")).also {
        require(!it.isEmpty && it.right <= width && it.bottom <= height) { "The region must be inside the captured screen." }
    }
}

internal fun resolveScreenLayout(args: JSONObject, width: Int, height: Int,
                                 defaults: AdvancedReferenceLayout? = null): ScreenLayoutMapping {
    require(width > 0 && height > 0)
    if (!args.has("layout")) return screenLayout(defaults?.policy ?: "shorter_edge", defaults?.anchor ?: "center", Rect(0, 0, width, height))
    val value = args.get("layout") as? JSONObject ?: throw IllegalArgumentException("Invalid screen layout")
    require(value.keys().asSequence().toSet() == setOf("policy", "anchor", "deviceWidth", "deviceHeight", "viewport")) {
        "Invalid screen layout fields"
    }
    require(screenLayoutInteger(value, "deviceWidth") == width && screenLayoutInteger(value, "deviceHeight") == height) {
        "This Layout was created for different screen dimensions"
    }
    val policy = value.get("policy") as? String ?: throw IllegalArgumentException("Invalid screen layout policy")
    val anchor = value.get("anchor") as? String ?: throw IllegalArgumentException("Invalid screen layout anchor")
    return screenLayout(policy, anchor, actualScreenRegion(value.get("viewport"), width, height))
}

private fun screenLayout(policy: String, anchor: String, viewport: Rect): ScreenLayoutMapping {
    require(policy in setOf("shorter_edge", "fit")) { "Invalid screen layout policy" }
    val factors = requireNotNull(SCREEN_ANCHORS[anchor]) { "Invalid screen layout anchor" }
    return ScreenLayoutMapping(policy == "fit", factors.first, factors.second, viewport)
}

private fun screenLayoutInteger(value: JSONObject, key: String): Int {
    val raw = value.get(key)
    require(raw is Int || raw is Long) { "$key must be a whole pixel value" }
    val number = (raw as Number).toLong()
    require(number in 0..Int.MAX_VALUE.toLong()) { "$key is outside the pixel range" }
    return number.toInt()
}

private val SCREEN_ANCHORS = mapOf(
    "top_left" to (0.0 to 0.0), "top" to (0.5 to 0.0), "top_right" to (1.0 to 0.0),
    "left" to (0.0 to 0.5), "center" to (0.5 to 0.5), "right" to (1.0 to 0.5),
    "bottom_left" to (0.0 to 1.0), "bottom" to (0.5 to 1.0), "bottom_right" to (1.0 to 1.0),
)
