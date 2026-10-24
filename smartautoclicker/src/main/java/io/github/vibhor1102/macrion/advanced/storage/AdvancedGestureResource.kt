/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.storage

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.round

/** A stable Python key and a separately editable display name. Geometry belongs to the macro. */
data class AdvancedGestureResource(val id: String, val name: String, val strokes: String,
    val geometry: AdvancedGestureGeometry? = null)

/** Null geometry on older alpha recordings means actual pixels, with no inferred reference. */
data class AdvancedGestureGeometry(val frameWidth: Int, val frameHeight: Int)

internal fun validateAdvancedGesture(resource: AdvancedGestureResource) {
    AdvancedMacroFormat.validateKey(resource.id)
    require(resource.name.isNotBlank() && resource.name.length <= 160) { "Invalid gesture name" }
    require(resource.strokes.length <= 128_000) { "Gesture is too large" }
    resource.geometry?.let { require(it.frameWidth > 0 && it.frameHeight > 0) { "Gesture reference dimensions must be positive" } }
    val strokes = JSONArray(resource.strokes)
    require(strokes.length() in 1..10) { "A gesture needs one to ten strokes" }
    fun number(json: JSONObject, key: String): Double {
        val value = json.get(key)
        require(value is Number && value.toDouble().isFinite()) { "Gesture values must be finite numbers" }
        return value.toDouble()
    }
    fun point(json: JSONObject) {
        require(json.keys().asSequence().toSet() == setOf("x", "y")) { "Invalid recorded point" }
        require(number(json, "x") in 0.0..Int.MAX_VALUE.toDouble() && number(json, "y") in 0.0..Int.MAX_VALUE.toDouble()) { "Invalid recorded point" }
        resource.geometry?.let {
            require(number(json, "x") < it.frameWidth && number(json, "y") < it.frameHeight) {
                "Recorded gesture is outside its reference display"
            }
        }
    }
    var nodesCount = 0
    for (i in 0 until strokes.length()) {
        val stroke = strokes.getJSONObject(i)
        require(stroke.keys().asSequence().toSet() == setOf("path", "duration", "start")) { "Invalid stroke" }
        val duration = number(stroke, "duration"); val start = number(stroke, "start")
        require(duration >= .001 && start >= 0 && round(duration * 1000) + round(start * 1000) <= 60_000) { "Invalid gesture timing" }
        val path = stroke.getJSONObject("path")
        require(path.keys().asSequence().toSet() == setOf("nodes")) { "Invalid path" }
        val nodes = path.getJSONArray("nodes")
        nodesCount += nodes.length()
        require(nodes.length() in 1..256 && nodesCount <= 1024) { "Too many gesture nodes" }
        for (j in 0 until nodes.length()) {
            val node = nodes.getJSONObject(j)
            require(node.keys().asSequence().toSet().let { "position" in it && (it - setOf("position", "controlIn", "controlOut")).isEmpty() }) { "Invalid node" }
            point(node.getJSONObject("position"))
            for (control in listOf("controlIn", "controlOut")) if (!node.isNull(control)) point(node.getJSONObject(control))
            if (nodes.length() == 1) require(node.isNull("controlIn") && node.isNull("controlOut")) { "A tap cannot have curve controls" }
            if (j > 0) require(nodes.getJSONObject(j - 1).isNull("controlOut") == node.isNull("controlIn")) { "Curve controls must be paired" }
        }
        if (nodes.length() > 1) require((1 until nodes.length()).any { j ->
            val first = nodes.getJSONObject(j - 1); val second = nodes.getJSONObject(j)
            !first.isNull("controlOut") || number(first.getJSONObject("position"), "x") != number(second.getJSONObject("position"), "x") ||
                number(first.getJSONObject("position"), "y") != number(second.getJSONObject("position"), "y")
        }) { "A swipe must move" }
    }
}

internal fun AdvancedMacroDraft.withRecordedGesture(strokes: String, name: String = "Gesture",
    geometry: AdvancedGestureGeometry? = null): Pair<AdvancedMacroDraft, AdvancedGestureResource> {
    val stem = name.lowercase().replace(Regex("[^a-z0-9_]+"), "_").trim('_').take(40).ifEmpty { "gesture" }
    val ids = gestures.map { it.id }.toSet()
    val id = generateSequence(1) { it + 1 }.map { "${stem}_$it" }.first { it !in ids }
    val gesture = AdvancedGestureResource(id, name, strokes, geometry)
    validateAdvancedGesture(gesture)
    val current = geometry?.let { withReferenceDisplay(it.frameWidth, it.frameHeight) } ?: this
    return current.copy(gestures = gestures + gesture) to gesture
}
