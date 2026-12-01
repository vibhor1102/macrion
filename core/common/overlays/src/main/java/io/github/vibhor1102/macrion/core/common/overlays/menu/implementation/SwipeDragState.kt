/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.overlays.menu.implementation

import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription

/** Only the pointer sequence that started a drag may commit its draft coordinates. */
internal class SwipeDragState(
    private val restore: (SwipeDescription) -> Unit,
    private val onDraggingChanged: (Boolean) -> Unit,
) {
    class Drag(val original: SwipeDescription)

    private var active: Drag? = null

    fun start(original: SwipeDescription): Drag = Drag(original).also {
        active = it
        onDraggingChanged(true)
    }

    fun owns(drag: Drag): Boolean = active === drag

    fun finish(drag: Drag, released: Boolean) {
        if (!owns(drag)) return
        active = null
        if (!released) restore(drag.original)
        onDraggingChanged(false)
    }

    fun cancel() {
        active?.let { finish(it, released = false) }
    }
}
