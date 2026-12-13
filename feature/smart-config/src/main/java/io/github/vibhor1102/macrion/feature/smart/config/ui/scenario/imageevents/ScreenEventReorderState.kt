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

    fun start(folder: String? = null) {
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
        items = drag?.original ?: return
        drag = null
    }
}

// The library retains a handle's detector across moves and calls onDragStopped for both
// cancellation and release. Read the current layout at pickup and commit only on release.
internal fun screenEventDragDetector(
    current: () -> ScreenEventReorderState,
    folder: String? = null,
    keepHandleVisible: (List<ScenarioListItem>) -> Unit = {},
    onPickup: () -> Unit,
) = DragGestureDetector { start, end, cancel, drag ->
    var active: ScreenEventReorderState? = null
    try {
        detectDragGestures(
            onDragStart = { position ->
                active = current().also { it.start(folder) }
                active?.let { keepHandleVisible(it.items) }
                start(position)
                onPickup()
            },
            onDragEnd = {
                end()
                active?.takeIf { it === current() }?.let {
                    it.finish()
                    keepHandleVisible(it.items)
                }
                active = null
            },
            onDragCancel = {
                active?.let {
                    it.cancel()
                    keepHandleVisible(it.items)
                }
                active = null
                cancel()
            },
            onDrag = drag,
        )
    } finally {
        // The handle may leave composition mid-gesture.
        active?.cancel()
    }
}
