/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.ui.compose.MultiTouchWorkspace
import io.github.vibhor1102.macrion.core.ui.compose.MultiTouchWorkspaceItem
import io.github.vibhor1102.macrion.core.ui.compose.NumericField
import io.github.vibhor1102.macrion.core.ui.views.itembrief.ItemBriefDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SplitDescription
import java.util.UUID
import io.github.vibhor1102.macrion.core.ui.R as UiR

private data class AdvancedTouchDraft(
    val key: String = UUID.randomUUID().toString(),
    val description: ItemBriefDescription = SwipeDescription(),
    val duration: String = "300",
    val start: String = "0",
) {
    val complete: Boolean get() = when (val item = description) {
        is ClickDescription -> item.position != null
        is SwipeDescription -> item.path != null || item.from != null && item.to != null
        else -> false
    }
    val valid: Boolean get() = complete && duration.toLongOrNull()?.let { ms ->
        start.toLongOrNull()?.let { offset -> ms in 1..59_999 && offset in 0..(60_000 - ms) }
    } == true
    fun timed(): ItemBriefDescription = when (val item = description) {
        is ClickDescription -> item.copy(pressDurationMs = duration.toLong(), startOffsetMs = start.toLong())
        is SwipeDescription -> item.copy(swipeDurationMs = duration.toLong(), startOffsetMs = start.toLong())
        else -> error("Unsupported touch")
    }
}

/** Reuses Smart's child tabs, add-touch menu and native screen selectors. */
@Composable
internal fun AdvancedMultiTouchEditor(
    json: String?, fields: AdvancedFormDraftState,
    onApply: (String) -> Unit, onDismiss: () -> Unit,
    registerBackHandler: ((() -> Unit)?) -> Unit,
) {
    var touches by fields.state("touches") {
        if (json == null) listOf(AdvancedTouchDraft(), AdvancedTouchDraft())
        else {
            val description = recordedGestureDescription(json)
            val strokes = (description as? SplitDescription)?.subDescriptions ?: listOf(description)
            strokes.map { item ->
                val duration = when (item) { is ClickDescription -> item.pressDurationMs; is SwipeDescription -> item.swipeDurationMs; else -> 300 }
                val start = when (item) { is ClickDescription -> item.startOffsetMs; is SwipeDescription -> item.startOffsetMs; else -> 0 }
                AdvancedTouchDraft(description = item, duration = duration.toString(), start = start.toString())
            }
        }
    }
    val tools = LocalAdvancedScreenTools.current
    fun replace(key: String, update: (AdvancedTouchDraft) -> AdvancedTouchDraft) {
        touches = touches.map { if (it.key == key) update(it) else it }
    }
    AdvancedStepScaffold(stringResource(R.string.advanced_step_multi_touch), busy = false, error = null,
        onBack = onDismiss, registerBackHandler = registerBackHandler,
        applyEnabled = touches.size in 2..10 && touches.all { it.valid },
        onApply = { onApply(recordedGestureJson(SplitDescription(touches.map { it.timed() }))) }) {
        MultiTouchWorkspace(
            items = touches.mapIndexed { index, touch ->
                val isClick = touch.description is ClickDescription
                val type = stringResource(if (isClick) R.string.advanced_step_tap else R.string.advanced_swipe)
                MultiTouchWorkspaceItem(touch.key, "$type ${index + 1}", type, touch.valid, R.string.advanced_step_delete_touch)
            },
            canDeleteChild = touches.size > 2,
            addClickLabel = stringResource(R.string.advanced_step_tap),
            addSwipeLabel = stringResource(R.string.advanced_swipe),
            onAddClick = {
                if (touches.size >= 10) null else {
                    touches = touches + AdvancedTouchDraft(description = ClickDescription(80), duration = "80")
                    touches.lastIndex
                }
            },
            onAddSwipe = {
                if (touches.size >= 10) null else { touches = touches + AdvancedTouchDraft(); touches.lastIndex }
            },
            onDeleteChild = { key -> if (touches.size > 2) touches = touches.filterNot { it.key == key } },
        ) { index ->
            val touch = touches[index]
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                NumericField(touch.duration, stringResource(if (touch.description is ClickDescription)
                    UiR.string.input_field_label_click_press_duration else UiR.string.input_field_label_swipe_duration),
                    touch.duration.toLongOrNull()?.let { it !in 1..59_999 } != false,
                    { value -> replace(touch.key) { it.copy(duration = value) } })
                NumericField(touch.start, stringResource(R.string.advanced_step_start_offset),
                    touch.start.toLongOrNull()?.let { it !in 0..59_999 } != false,
                    { value -> replace(touch.key) { it.copy(start = value) } })
                val summary = when (val item = touch.description) {
                    is ClickDescription -> item.position?.let { "${it.x.toInt()}, ${it.y.toInt()}" }
                    is SwipeDescription -> if (touch.complete) "${item.from?.x?.toInt() ?: item.path?.start?.x?.toInt()}, ${item.from?.y?.toInt() ?: item.path?.start?.y?.toInt()} → ${item.to?.x?.toInt() ?: item.path?.end?.x?.toInt()}, ${item.to?.y?.toInt() ?: item.path?.end?.y?.toInt()}" else null
                    else -> null
                }
                io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceCard(
                    title = stringResource(R.string.advanced_screen_position),
                    description = summary ?: stringResource(R.string.advanced_step_choose_position),
                    enabled = tools != null,
                    onClick = { tools?.invoke(AdvancedScreenTool.Position(touch.description) { result ->
                        replace(touch.key) { it.copy(description = result) }
                    }) },
                )
            }
        }
    }
}
