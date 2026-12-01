/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Owns brief panel visibility and invalidates idle delays as soon as input changes. */
internal class BriefPanelVisibility {
    private data class State(
        val visible: Boolean = false,
        val autoHideEnabled: Boolean = true,
        val pointerDown: Boolean = false,
        val scrolling: Boolean = false,
        val revision: Long = 0,
    )

    private var state by mutableStateOf(State())

    val isVisible: Boolean
        get() = state.visible

    val idleRevision: Long?
        get() = state.takeIf { it.visible && it.autoHideEnabled && !it.pointerDown && !it.scrolling }?.revision

    fun reveal() {
        state = state.copy(visible = true, revision = state.revision + 1)
    }

    fun hide() {
        state = state.copy(visible = false, pointerDown = false, scrolling = false)
    }

    fun onIdleTimeout(revision: Long) {
        if (revision == idleRevision) hide()
    }

    fun setAutoHideEnabled(enabled: Boolean) {
        if (state.autoHideEnabled == enabled) return
        state = state.copy(autoHideEnabled = enabled, revision = state.revision + 1)
    }

    fun onPointerDown() {
        state = state.copy(visible = true, pointerDown = true, revision = state.revision + 1)
    }

    fun onPointerUp() {
        if (!state.pointerDown) return
        state = state.copy(pointerDown = false, revision = state.revision + 1)
    }

    fun setScrolling(scrolling: Boolean) {
        if (!state.visible || state.scrolling == scrolling) return
        state = state.copy(scrolling = scrolling, revision = state.revision + 1)
    }
}
