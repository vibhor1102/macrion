/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import io.github.vibhor1102.macrion.advanced.storage.*
import java.io.ByteArrayOutputStream
import java.util.UUID
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import io.github.vibhor1102.macrion.advanced.overlay.withCapturedColorTarget
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Point
import android.graphics.Rect
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.vibhor1102.macrion.core.base.gesture.SwipeNode
import io.github.vibhor1102.macrion.core.base.gesture.SwipePath
import io.github.vibhor1102.macrion.core.base.gesture.SwipePoint
import io.github.vibhor1102.macrion.core.ui.views.itembrief.ItemBriefDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SplitDescription
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import io.github.vibhor1102.macrion.advanced.proof.onDisplay

/** Requests keep the owning editor alive; result callbacks belong to its current child draft. */
internal sealed interface AdvancedScreenTool {
    data class ExternalAction(val onConfirm: (String) -> Unit) : AdvancedScreenTool
    data class Position(val description: ItemBriefDescription, val onConfirm: (ItemBriefDescription) -> Unit) : AdvancedScreenTool
    data class Capture(val color: Boolean, val onConfirm: (Rect, Bitmap, Int, Int) -> Unit) : AdvancedScreenTool
    data class Branch(val title: String, val draft: AdvancedMacroDraft, val block: PythonSourceBlock,
        val record: Boolean = false, val onConfirm: (AdvancedMacroDraft) -> Boolean,
        val onReturn: () -> Unit = {}) : AdvancedScreenTool
}
internal val LocalAdvancedScreenTools = staticCompositionLocalOf<((AdvancedScreenTool) -> Unit)?> { null }
internal val LocalAdvancedDisplaySize = staticCompositionLocalOf<Point?> { null }

internal fun recordedGestureJson(description: ItemBriefDescription): String {
    val result = JSONArray()
    fun add(item: ItemBriefDescription) {
        when (item) {
            is SplitDescription -> item.subDescriptions.forEach(::add)
            is ClickDescription -> {
                val point = requireNotNull(item.position)
                val path = SwipePath(listOf(SwipeNode(SwipePoint(point))))
                result.put(JSONObject().put("path", JSONObject(Json { encodeDefaults = false }.encodeToString(path)))
                    .put("duration", item.pressDurationMs.coerceAtLeast(1) / 1000.0)
                    .put("start", item.startOffsetMs / 1000.0))
            }
            is SwipeDescription -> {
                val path = item.path ?: SwipePath.line(SwipePoint(requireNotNull(item.from)), SwipePoint(requireNotNull(item.to)))
                result.put(JSONObject().put("path", JSONObject(Json { encodeDefaults = false }.encodeToString(path)))
                    .put("duration", item.swipeDurationMs.coerceAtLeast(1) / 1000.0)
                    .put("start", item.startOffsetMs / 1000.0))
            }
            else -> error("This item is not a touch gesture")
        }
    }
    add(description)
    require(result.length() in 1..10)
    return result.toString()
}

internal fun recordedGestureDescription(json: String): ItemBriefDescription = JSONArray(json).let { strokes ->
    val descriptions = (0 until strokes.length()).map { index ->
        val stroke = strokes.getJSONObject(index)
        val path = Json.decodeFromString<SwipePath>(stroke.getJSONObject("path").toString())
        val duration = (stroke.getDouble("duration") * 1000).toLong()
        val start = (stroke.getDouble("start") * 1000).toLong()
        if (path.nodes.size == 1) ClickDescription(duration, PointF(path.start.x, path.start.y), startOffsetMs = start)
        else SwipeDescription(duration, PointF(path.start.x, path.start.y), PointF(path.end.x, path.end.y), start, path)
    }
    if (descriptions.size == 1) descriptions.single() else SplitDescription(descriptions)
}

internal fun PythonSourceStatement.screenGesture(draft: AdvancedMacroDraft? = null, dimensions: Point? = null): ItemBriefDescription? = runCatching {
    gesture?.let { gesture ->
        val json = gesture.resourceId?.let { id -> draft?.gestures?.find { it.id == id }?.let { resource ->
            (dimensions?.let { resource.onDisplay(it, draft.effectiveReferenceLayout()) } ?: resource).strokes
        } } ?: gesture.strokes
        return@runCatching recordedGestureDescription(json)
    }
    fun number(index: Int, keyword: String): Double? {
        val value = expressions.firstOrNull { it.id.endsWith("/argument/$index") || it.id.endsWith("/keyword/$keyword") }?.value
        return when (value) {
            is PythonSourceValue.IntegerLiteral -> value.value.toDouble()
            is PythonSourceValue.DecimalLiteral -> value.value
            else -> null
        }
    }
    when {
        title.startsWith("macro.tap(") -> ClickDescription(((number(2, "duration") ?: .08) * 1000).toLong(),
            PointF(number(0, "x")?.toFloat() ?: return@runCatching null, number(1, "y")?.toFloat() ?: return@runCatching null))
        title.startsWith("macro.swipe(") -> SwipeDescription(((number(4, "duration") ?: .3) * 1000).toLong(),
            PointF(number(0, "start_x")?.toFloat() ?: return@runCatching null, number(1, "start_y")?.toFloat() ?: return@runCatching null),
            PointF(number(2, "end_x")?.toFloat() ?: return@runCatching null, number(3, "end_y")?.toFloat() ?: return@runCatching null))
        else -> null
    }
}.getOrNull()

internal data class AdvancedResourceDraftAccess(val read: () -> AdvancedMacroDraft, val update: (AdvancedMacroDraft) -> Boolean)
internal val LocalAdvancedResourceDraft = staticCompositionLocalOf<AdvancedResourceDraftAccess?> { null }
internal val LocalAdvancedTargetCapture = staticCompositionLocalOf<((Boolean, (String) -> Unit) -> Unit)?> { null }

/** Captured targets belong to this transaction until its owner applies it. */
@Composable
internal fun AdvancedDraftScreenTools(
    draft: () -> AdvancedMacroDraft,
    update: (AdvancedMacroDraft) -> Boolean,
    content: @Composable () -> Unit,
) {
    val tools = LocalAdvancedScreenTools.current
    val capture: ((Boolean, (String) -> Unit) -> Unit)? = tools?.let { dispatch -> { color, picked ->
        dispatch(AdvancedScreenTool.Capture(color) { area, bitmap, width, height ->
            try {
                val current = draft().withReferenceDisplay(width, height)
                val id = "target_" + UUID.randomUUID().toString().replace("-", "")
                val rect = AdvancedScreenRect(area.left, area.top, area.right, area.bottom)
                val updated = if (color) {
                    current.withCapturedColorTarget(id, "Color ${current.colorTargets.size + 1}", bitmap, width, height, rect)
                } else {
                    val bytes = ByteArrayOutputStream().use { output ->
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                        output.toByteArray()
                    }
                    current.copy(imageTargets = current.imageTargets + AdvancedImageTarget(id,
                        "Image ${current.imageTargets.size + 1}", bytes,
                        geometry = AdvancedImageGeometry(width, height, rect)))
                }
                if (update(updated)) picked(id)
            } finally { bitmap.recycle() }
        })
    } }
    CompositionLocalProvider(LocalAdvancedTargetCapture provides capture,
        LocalAdvancedResourceDraft provides AdvancedResourceDraftAccess(draft, update), content = content)
}

internal fun PythonSourceStatement.screenBranches(): List<PythonSourceBlock> {
    val guard = blocks.singleOrNull()?.statements?.singleOrNull()
    return if (executionGroup != null && expressions.any { it.id.endsWith("/expression/entry_predicate") } &&
        guard?.kind == "If" && guard.blocks.firstOrNull { it.label == "Body" }?.entryResults.orEmpty().any { guard.title.trim() == "if ${it.binding}.allowed:" }) guard.blocks else blocks
}

/** JSON's null spelling is different from Python; never paste raw arbitrary JSON into source. */
internal fun recordedGesturePythonLiteral(json: String): String {
    fun render(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "None"
        is JSONObject -> value.keys().asSequence().joinToString(prefix = "{", postfix = "}") { key ->
            JSONObject.quote(key) + ": " + render(value.get(key))
        }
        is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") { render(value.get(it)) }
        is Boolean -> if (value) "True" else "False"
        is Number -> value.toString()
        is String -> JSONObject.quote(value)
        else -> error("Unsupported recorded gesture value")
    }
    return render(JSONArray(json))
}

/** A fixed gesture handle changes only its coordinates/path, preserving other Python inputs. */
internal fun movedScreenGestureSource(source: String, statement: PythonSourceStatement, moved: ItemBriefDescription): String? {
    val gesture = statement.gesture
    if (gesture != null) {
        val span = gesture.span
        return source.replaceRange(span.start, span.end, "macro.gesture(${recordedGesturePythonLiteral(recordedGestureJson(moved))})")
    }
    val points = when (moved) {
        is ClickDescription -> listOfNotNull(moved.position)
        is SwipeDescription -> listOfNotNull(moved.from, moved.to)
        else -> return null
    }
    val names = if (points.size == 1) listOf("x", "y") else listOf("start_x", "start_y", "end_x", "end_y")
    val values = points.flatMap { listOf(it.x.toLong(), it.y.toLong()) }
    if (values.size != names.size) return null
    val patches = names.mapIndexed { index, name ->
        val field = statement.expressions.firstOrNull { it.id.endsWith("/argument/$index") || it.id.endsWith("/keyword/$name") }
            ?: return null
        field.span to values[index].toString()
    }
    var result = source
    patches.sortedByDescending { it.first.start }.forEach { (span, value) -> result = result.replaceRange(span.start, span.end, value) }
    return result
}

/** Resolve resources for existing step controls without changing the parsed source or its spans. */
internal fun PythonSourceStatement.withGestureResource(draft: AdvancedMacroDraft?, dimensions: Point? = null): PythonSourceStatement {
    val reference = gesture?.resourceId ?: return this
    val resource = draft?.gestures?.find { it.id == reference }?.let { resource ->
        runCatching { dimensions?.let { resource.onDisplay(it, draft.effectiveReferenceLayout()) } ?: resource }.getOrNull()
    }
    return copy(gesture = resource?.let { gesture?.copy(strokes = it.strokes) })
}
