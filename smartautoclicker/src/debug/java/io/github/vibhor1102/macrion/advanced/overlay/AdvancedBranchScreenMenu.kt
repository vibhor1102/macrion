/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import androidx.compose.foundation.layout.*
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.clickable
import androidx.compose.ui.Modifier
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDraft
import io.github.vibhor1102.macrion.advanced.storage.AdvancedGestureGeometry
import io.github.vibhor1102.macrion.advanced.storage.withRecordedGesture
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.Toast
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.lifecycleScope
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.source.*
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.overlays.menu.OverlayMenuButton
import io.github.vibhor1102.macrion.core.common.overlays.menu.createOverlayMenuLayout
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.BriefHandleMove
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.focusedHandlePosition
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.withFocusedHandleMoved
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.MoveToDialog
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ActionCarouselDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.NumberedActionPreview
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.ItemBrief
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.ItemBriefMenu
import io.github.vibhor1102.macrion.core.ui.views.itembrief.ItemBriefDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.reorder.ItemsReorderDialog
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.reorder.ReorderItemDescriptor
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.ItemBriefControlsState
import io.github.vibhor1102.macrion.core.common.overlays.R as OverlayR
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** Smart's carousel and recorder, backed by one isolated Python branch draft. */
internal class AdvancedBranchScreenMenu(
    private val request: AdvancedScreenTool.Branch,
    private val tools: (AdvancedScreenTool) -> Unit,
    private val test: suspend (ItemBriefDescription) -> Unit,
) : ItemBriefMenu(UiR.style.AppTheme, R.string.advanced_screen_empty) {
    private var draft = request.draft
    private val controller by lazy { SourceEditorProofController(PythonSourceAnalyzer(context.applicationContext), lifecycleScope, request.draft.source, onSourceSaved = { draft = draft.copy(source = it) }) }
    private var rows = emptyList<PythonSourceStatement>()
    private var recordingStarted = false
    private var previewBusy = false

    override fun onCreateMenu(layoutInflater: LayoutInflater): ViewGroup = createOverlayMenuLayout(context, listOf(
        OverlayMenuButton(OverlayR.id.btn_back, UiR.drawable.ic_back, R.string.advanced_native_close),
        OverlayMenuButton(OverlayR.id.btn_record_swipe, UiR.drawable.ic_gesture_record, R.string.advanced_record),
        OverlayMenuButton(OverlayR.id.btn_confirm, UiR.drawable.ic_add, R.string.advanced_step_add),
        OverlayMenuButton(OverlayR.id.btn_hide_overlay, UiR.drawable.ic_visible_on, R.string.advanced_native_editor),
        OverlayMenuButton(OverlayR.id.btn_move, UiR.drawable.ic_move, R.string.overlay_macro_proof_move),
    ))

    override fun onCreate() {
        super.onCreate()
        lifecycleScope.launch {
            controller.state.collect { state ->
                val block = state.analysis?.findBranch(request.block.id)
                val owner = state.analysis?.statements?.firstOrNull { definition -> definition.blocks.any { it.id == block?.id } }
                val content = block?.statements.orEmpty().let { if (owner?.flowLabel != null) it.drop(1) else it }
                rows = content.filter { it.kind != "Pass" }
                updateItemList(rows.mapIndexed { index, statement -> ItemBrief(Identifier(id = (index + 1).toLong()), statement) })
                updatePreview()
                if (state.canEditStructure && request.record && !recordingStarted) {
                    recordingStarted = true
                    record()
                }
            }
        }
    }

    override fun onDestroy() { controller.close(); super.onDestroy() }

    @Composable
    override fun ItemBriefContent(item: ItemBrief, orientation: Int, onClick: () -> Unit) {
        val statement = item.data as PythonSourceStatement
        io.github.vibhor1102.macrion.core.ui.compose.BriefItemCard(orientation, onClick) {
            androidx.compose.foundation.layout.Row(
                Modifier.fillMaxSize().padding(horizontal = 16.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                androidx.compose.foundation.layout.Column(Modifier.weight(1f)) {
                    Text(screenTitle(statement), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        style = androidx.compose.material3.MaterialTheme.typography.titleMedium)
                    Text(request.title, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        style = androidx.compose.material3.MaterialTheme.typography.bodyMedium)
                }
                Icon(painterResource(if (statement.screenGesture(draft, displayConfigManager.displayConfig.sizePx) is SwipeDescription) UiR.drawable.ic_swipe else UiR.drawable.ic_click), null)
            }
        }
    }

    override fun onFocusedItemChanged(index: Int) { super.onFocusedItemChanged(index); updatePreview() }
    private fun updatePreview() {
        val index = getFocusedItemIndex()
        val selected = rows.getOrNull(index)
        val previews = rows.mapIndexedNotNull { order, row -> row.screenGesture(draft, displayConfigManager.displayConfig.sizePx)?.let { NumberedActionPreview(order + 1, it) } }
        briefViewBinding.viewBrief.setDescription(ActionCarouselDescription(previews, index + 1))
        briefViewBinding.updateControls(ItemBriefControlsState(
            indexText = "${if (rows.isEmpty()) 0 else index + 1}/${rows.size}",
            canDelete = selected?.canDelete == true && !previewBusy,
            canReorder = rows.size > 1 && !previewBusy,
            canSelectPosition = rows.size > 1 && !previewBusy,
            canPlay = selected?.screenGesture(draft, displayConfigManager.displayConfig.sizePx) != null && !previewBusy,
        ))
    }

    override fun onMenuItemClicked(viewId: Int) {
        if (previewBusy) return
        when (viewId) {
            OverlayR.id.btn_back -> back()
            OverlayR.id.btn_record_swipe -> record()
            OverlayR.id.btn_confirm -> edit(null)
        }
    }

    override fun back() {
        if (isGestureCaptureStarted()) { stopGestureCapture(); return }
        val current = controller.state.value
        if (current.isApplying || current.isAnalyzing || previewBusy) return
        if (request.onConfirm(draft.copy(source = current.source))) {
            super.back()
            request.onReturn()
        }
        else Toast.makeText(context, R.string.advanced_step_stale, Toast.LENGTH_LONG).show()
    }

    private fun record() {
        if (!controller.state.value.canEditStructure || isGestureCaptureStarted()) return
        startGestureCapture { description, finished ->
            if (finished && description != null) {
                val block = controller.state.value.analysis?.findBranch(request.block.id) ?: return@startGestureCapture
                val size = displayConfigManager.displayConfig.sizePx
                val (updated, gesture) = draft.withRecordedGesture(recordedGestureJson(description),
                    geometry = AdvancedGestureGeometry(size.x, size.y))
                draft = updated
                controller.insertStatement(block, PythonSourceTemplate.GestureResource(gesture.id))
            }
        }
    }

    override fun onItemBriefClicked(index: Int, item: ItemBrief) { edit(item.data as PythonSourceStatement) }
    private fun edit(statement: PythonSourceStatement?) {
        val state = controller.state.value
        val analysis = state.analysis ?: return
        val block = analysis.findBranch(request.block.id) ?: return
        if (!state.canEditStructure) return
        if (statement != null && statement.blocks.isNotEmpty()) {
            overlayManager.navigateTo(context, AdvancedBranchChoiceDialog(statement,
                onEdit = { openStep(statement, block, analysis) }, onBranch = { child ->
                    overlayManager.navigateTo(context, AdvancedBranchScreenMenu(
                        request.copy(title = request.title + " › " + child.label, draft = draft.copy(source = state.source), block = child, record = false,
                            onConfirm = { updated -> draft = updated; controller.setSource(updated.source); true },
                            onReturn = {}), tools, test), hideCurrent = true)
                }), hideCurrent = true)
        } else openStep(statement, block, analysis)
    }
    private fun openStep(statement: PythonSourceStatement?, block: PythonSourceBlock, analysis: PythonSourceAnalysis) {
        val stepRequest = statement?.let { AdvancedStepRequest.Edit(analysis.revision, it, block) }
            ?: AdvancedStepRequest.Insert(analysis.revision, block)
        overlayManager.navigateTo(context, AdvancedScreenStepDialog(stepRequest, draft.copy(source = controller.state.value.source),
            tools, onConfirm = { updated -> draft = updated; controller.setSource(updated.source); true }), hideCurrent = true)
    }
    override fun onDeleteItemClicked(index: Int) { rows.getOrNull(index)?.let(controller::deleteStatement) }
    override fun onMoveItemClicked(from: Int, to: Int) {
        if (kotlin.math.abs(to - from) == 1) rows.getOrNull(from)?.let { controller.moveStatement(it, to - from) }
    }
    override fun onReorderClicked() {
        val initial = controller.state.value
        val block = initial.analysis?.findBranch(request.block.id) ?: return
        if (!initial.canEditStructure || previewBusy) return
        val items = rows.mapIndexed { index, row -> ItemBrief(Identifier(id = (index + 1).toLong()), row) }
        overlayManager.navigateTo(context, ItemsReorderDialog(UiR.style.AppTheme, R.string.advanced_move_steps,
            flowOf(items), { item -> ReorderItemDescriptor(screenTitle(item.data as PythonSourceStatement)) },
            onSaveOrder = { reordered ->
                val visible = rows.map { it.id }.toSet()
                var next = 0
                val desired = block.statements.map { original ->
                    if (original.id in visible) (reordered[next++].data as PythonSourceStatement).id else original.id
                }
                val order = block.statements.map { it.id }.toMutableList()
                previewBusy = true
                lifecycleScope.launch {
                    try {
                        desired.forEachIndexed { target, id ->
                            var from = order.indexOf(id)
                            while (from > target) {
                                val before = controller.state.value
                                val live = before.analysis?.findBranch(request.block.id) ?: error("Branch changed")
                                controller.moveStatement(live.statements[from], -1)
                                val after = controller.state.first { !it.isApplying && !it.isAnalyzing }
                                check(after.source != before.source) { after.message ?: "Could not move this step" }
                                order.add(from - 1, order.removeAt(from)); from--
                            }
                        }
                    } catch (error: Exception) {
                        if (error is kotlinx.coroutines.CancellationException) throw error
                        controller.setSource(initial.source)
                        Toast.makeText(context, error.message, Toast.LENGTH_LONG).show()
                    } finally { previewBusy = false; updatePreview() }
                }
            }), hideCurrent = true)
    }
    override fun onItemPositionCardClicked(index: Int, itemCount: Int) {
        if (itemCount < 2) return
        overlayManager.navigateTo(context, MoveToDialog(theme = UiR.style.AppTheme, defaultValue = index + 1,
            itemCount = itemCount, titleRes = OverlayR.string.dialog_jump_to_title,
            onValueSelected = { briefViewBinding.scrollToItem((it - 1).coerceIn(0, itemCount - 1)) }))
    }

    override fun onHandleMoved(move: BriefHandleMove): (() -> Boolean)? {
        val before = controller.state.value
        if (!before.canEditStructure || previewBusy || getFocusedItemBrief()?.id != move.actionId) return null
        val selected = getFocusedItemBrief()?.data as? PythonSourceStatement ?: return null
        val description = selected.screenGesture(draft, displayConfigManager.displayConfig.sizePx) ?: return null
        val bounds = displayConfigManager.displayConfig.sizePx
        if (!move.newPosition.x.isFinite() || !move.newPosition.y.isFinite() ||
            move.newPosition.x < 0f || move.newPosition.x >= bounds.x || move.newPosition.y < 0f || move.newPosition.y >= bounds.y ||
            description.focusedHandlePosition(move.handle) != move.handle.position) return null
        val moved = description.withFocusedHandleMoved(move.handle, move.newPosition)
        selected.gesture?.resourceId?.let { id ->
            val resource = draft.gestures.find { it.id == id } ?: return null
            val replacement = resource.copy(strokes = recordedGestureJson(moved), geometry = AdvancedGestureGeometry(bounds.x, bounds.y))
            draft = draft.copy(gestures = draft.gestures.map { if (it.id == id) replacement else it })
            updatePreview()
            return {
                if (draft.gestures.find { it.id == id } == replacement) { draft = draft.copy(gestures = draft.gestures.map { if (it.id == id) resource else it }); updatePreview(); true } else false
            }
        }
        val changed = movedScreenGestureSource(before.source, selected, moved) ?: return null
        if (changed == before.source) return null
        controller.setSource(changed)
        return {
            if (controller.state.value.source == changed) { controller.setSource(before.source); true } else false
        }
    }

    override fun onPlayItemClicked(index: Int) {
        val description = rows.getOrNull(index)?.screenGesture(draft, displayConfigManager.displayConfig.sizePx) ?: return
        if (previewBusy) return
        previewBusy = true
        setOverlayViewVisibility(false)
        lifecycleScope.launch {
            try { test(description) }
            catch (error: Exception) { if (error is kotlinx.coroutines.CancellationException) throw error
                Toast.makeText(context, error.message, Toast.LENGTH_LONG).show() }
            finally { previewBusy = false; setOverlayViewVisibility(true); updatePreview() }
        }
    }
}

internal fun PythonSourceAnalysis.findBranch(id: String): PythonSourceBlock? {
    fun visit(block: PythonSourceBlock): PythonSourceBlock? {
        if (block.id == id) return block
        block.statements.forEach { statement -> statement.blocks.forEach { child -> visit(child)?.let { return it } } }
        return null
    }
    return rootBlock?.let(::visit)
}
private fun screenTitle(statement: PythonSourceStatement): String = statement.name ?: when {
    statement.gesture != null -> "Recorded gesture"
    statement.title.startsWith("macro.tap(") -> "Tap"
    statement.title.startsWith("macro.swipe(") -> "Swipe"
    else -> statement.title.take(120)
}
