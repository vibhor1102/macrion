/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.graphics.Point
import io.github.vibhor1102.macrion.advanced.storage.AdvancedGestureGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedGestureResource
import io.github.vibhor1102.macrion.advanced.storage.AdvancedReferenceLayout
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedGesture
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.round

/** A detached transformation of every anchor/control, preserving all finger timing. */
internal fun mapAdvancedGesturePaths(strokes: JSONArray, reference: AdvancedGestureGeometry?,
    mapping: ScreenLayoutMapping): JSONArray {
    val result = JSONArray(strokes.toString())
    if (reference == null) return result
    mapping.scale(reference.frameWidth, reference.frameHeight)
    require(result.length() in 1..10) { "Invalid stroke count" }
    var count = 0
    for (i in 0 until result.length()) {
        val nodes = result.getJSONObject(i).getJSONObject("path").getJSONArray("nodes")
        count += nodes.length()
        require(nodes.length() in 1..256 && count <= 1024) { "Recorded path is too large" }
        for (j in 0 until nodes.length()) {
            val node = nodes.getJSONObject(j)
            for (key in listOf("position", "controlIn", "controlOut")) if (!node.isNull(key)) {
                val raw = node.getJSONObject(key)
                require(raw.keys().asSequence().toSet() == setOf("x", "y")) { "Invalid recorded point" }
                val x = raw.get("x"); val y = raw.get("y")
                require(x is Number && y is Number) { "Recorded points must contain numbers" }
                val point = mapping.point(x.toDouble(), y.toDouble(), reference.frameWidth, reference.frameHeight)
                node.put(key, JSONObject().put("x", point.x.toDouble()).put("y", point.y.toDouble()))
            }
        }
    }
    return result
}

/** Screen tools use exactly the runtime mapping, then store edits in that device's reference. */
internal fun AdvancedGestureResource.onDisplay(dimensions: Point, defaults: AdvancedReferenceLayout?): AdvancedGestureResource {
    validateAdvancedGesture(this)
    if (geometry == null) return this
    val mapped = mapAdvancedGesturePaths(JSONArray(strokes), geometry,
        resolveScreenLayout(JSONObject(), dimensions.x, dimensions.y, defaults))
    return copy(strokes = mapped.toString(), geometry = AdvancedGestureGeometry(dimensions.x, dimensions.y))
}

/** Resolve named/reference geometry before the existing physical gesture validation/dispatch. */
internal fun resolveAdvancedGesturePayload(arguments: JSONObject, dimensions: Point,
    resources: Map<String, AdvancedGestureResource>, defaults: AdvancedReferenceLayout?): JSONObject {
    val named = arguments.has("resource")
    val fields = arguments.keys().asSequence().toSet()
    val allowed = setOf(if (named) "resource" else "strokes", "layout", "referenceWidth", "referenceHeight")
    require(fields.all { it in allowed }) { "Invalid recorded gesture fields" }
    val resource = if (named) {
        val key = arguments.get("resource") as? String ?: error("A gesture needs a resource key")
        requireNotNull(resources[key]) { "Unknown gesture resource: $key" }.also(::validateAdvancedGesture)
    } else null
    val explicitReference = if (arguments.has("layout")) {
        fun dimension(key: String): Int {
            val value = arguments.get(key)
            require(value is Int || value is Long) { "Gesture reference dimensions must be whole pixels" }
            val number = (value as Number).toLong()
            require(number in 1..Int.MAX_VALUE.toLong()) { "Invalid gesture reference dimensions" }
            return number.toInt()
        }
        AdvancedGestureGeometry(dimension("referenceWidth"), dimension("referenceHeight"))
    } else {
        require(!arguments.has("referenceWidth") && !arguments.has("referenceHeight")) { "Gesture reference requires a Layout" }
        null
    }
    val mapping = resolveScreenLayout(arguments, dimensions.x, dimensions.y, defaults)
    val strokes = resource?.let { saved -> JSONArray().also { converted ->
        val original = JSONArray(saved.strokes)
        for (i in 0 until original.length()) {
            val stroke = original.getJSONObject(i)
            converted.put(JSONObject().put("path", stroke.getJSONObject("path"))
                .put("durationMs", round(stroke.getDouble("duration") * 1000).toLong())
                .put("startMs", round(stroke.getDouble("start") * 1000).toLong()))
        }
    } } ?: arguments.getJSONArray("strokes")
    return JSONObject().put("strokes", mapAdvancedGesturePaths(strokes, resource?.geometry ?: explicitReference, mapping))
}
