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
    private var origin: List<ScenarioListItem>? = null

    fun start() {
        origin = items
    }

    fun move(fromKey: Any, toKey: Any) {
        if (origin == null) return
        move(items.indexOfFirst { it.key == fromKey }, items.indexOfFirst { it.key == toKey })
    }

    private fun move(from: Int, to: Int) {
        items = ScenarioFolderReorderHelper.moveItem(items, from, to)
    }

    fun moveOnce(from: Int, to: Int): Boolean {
        if (origin != null) return false
        start()
        move(from, to)
        return finish()
    }

    fun finish(): Boolean {
        val before = origin ?: return false
        origin = null
        if (before == items) return false
        if (save(before, items)) return true
        items = before
        return false
    }

    fun cancel() {
        items = origin ?: return
        origin = null
    }
}

// The library retains a handle's detector across moves and calls onDragStopped for both
// cancellation and release. Read the current layout at pickup and commit only on release.
internal fun screenEventDragDetector(
    current: () -> ScreenEventReorderState,
    onPickup: () -> Unit,
) = DragGestureDetector { start, end, cancel, drag ->
    var active: ScreenEventReorderState? = null
    try {
        detectDragGestures(
            onDragStart = { position ->
                active = current().also { it.start() }
                start(position)
                onPickup()
            },
            onDragEnd = {
                end()
                active?.takeIf { it === current() }?.finish()
                active = null
            },
            onDragCancel = {
                active?.cancel()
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
