package io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.imageevents

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import sh.calvin.reorderable.DragGestureDetector

/** One visible layout per draft. Keep accepted drops visible until the editor emits its next draft. */
internal class ScreenEventReorderState(
    initial: List<ScenarioListItem>,
    private val save: (List<ScenarioListItem>, List<ScenarioListItem>) -> Boolean,
) {
    var items by mutableStateOf(initial)
        private set

    private data class Drag(
        val original: List<ScenarioListItem>,
        val groups: Map<Any, List<ScenarioListItem>> = emptyMap(),
    )

    private var drag: Drag? = null

    // Only keep the rows that were on screen at pickup for the short exit animation.
    // These are display-only rows, excluded from drop targets and the saved order.
    var foldingRows by mutableStateOf<Map<Any, List<ScenarioListItem>>>(emptyMap())
        private set

    fun displayItems(): List<ScenarioListItem> {
        if (foldingRows.isEmpty()) return items
        return buildList {
            for (item in items) {
                add(item)
                foldingRows[item.key]?.let { addAll(it) }
            }
        }
    }

    fun endFold() {
        foldingRows = emptyMap()
    }

    fun start(folder: String? = null, visibleKeys: Set<Any> = emptySet()) {
        endFold()
        if (folder == null) {
            drag = Drag(items)
            return
        }

        // A folder drag presents one row per top-level unit. This keeps the handle on
        // screen when crossing tall folders without editing any expansion preferences.
        val groups = mutableMapOf<Any, List<ScenarioListItem>>()
        val compact = mutableListOf<ScenarioListItem>()
        var index = 0
        while (index < items.size) {
            val row = items[index]
            if (row is ScenarioListItem.FolderHeader && row.isExpanded) {
                val end = ScenarioFolderReorderHelper.folderEnd(items, index)
                groups[row.key] = items.subList(index, end + 1)
                compact.add(row.copy(isExpanded = false))
                index = end + 1
            } else {
                compact.add(row)
                index++
            }
        }
        if (visibleKeys.isNotEmpty()) {
            foldingRows = groups.mapValues { (_, group) ->
                group.filter { it !is ScenarioListItem.FolderHeader && it.key in visibleKeys }
            }.filterValues { it.isNotEmpty() }
        }
        drag = Drag(items, groups)
        items = compact
    }

    fun move(fromKey: Any, toKey: Any) {
        if (drag == null) return
        move(items.indexOfFirst { it.key == fromKey }, items.indexOfFirst { it.key == toKey })
    }

    private fun move(from: Int, to: Int) {
        items = ScenarioFolderReorderHelper.moveItem(items, from, to)
    }

    fun moveOnce(from: Int, to: Int): Boolean {
        if (drag != null) return false
        start()
        move(from, to)
        return finish()
    }

    fun finish(): Boolean {
        endFold()
        val session = drag ?: return false
        drag = null
        val before = session.original
        if (session.groups.isNotEmpty()) {
            items = items.flatMap { session.groups[it.key] ?: listOf(it) }
        }
        if (before == items) return false
        if (save(before, items)) return true
        items = before
        return false
    }

    fun cancel() {
        endFold()
        items = drag?.original ?: return
        drag = null
    }
}

// The library retains a handle's detector across moves and calls onDragStopped for both
// cancellation and release. Read the current layout at pickup and commit only on release.
internal fun screenEventDragDetector(
    current: () -> ScreenEventReorderState,
    folder: String? = null,
    visibleKeys: () -> Set<Any> = { emptySet() },
    keepHandleVisible: (List<ScenarioListItem>, Boolean) -> Unit = { _, _ -> },
    onPickup: () -> Unit,
) = DragGestureDetector { start, end, cancel, drag ->
    var active: ScreenEventReorderState? = null
    try {
        detectDragGestures(
            onDragStart = { position ->
                active = current().also { it.start(folder, visibleKeys()) }
                active?.let { keepHandleVisible(it.displayItems(), true) }
                start(position)
                onPickup()
            },
            onDragEnd = {
                end()
                active?.takeIf { it === current() }?.let {
                    it.finish()
                    keepHandleVisible(it.items, false)
                }
                active = null
            },
            onDragCancel = {
                active?.let {
                    it.cancel()
                    keepHandleVisible(it.items, false)
                }
                active = null
                cancel()
            },
            onDrag = drag,
        )
    } finally {
        // The handle may leave composition mid-gesture.
        active?.let {
            it.cancel()
            keepHandleVisible(it.items, false)
        }
    }
}
