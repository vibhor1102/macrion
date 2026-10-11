/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.overlays.menu

import androidx.annotation.StyleRes
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import dagger.hilt.EntryPoints
import io.github.vibhor1102.macrion.core.common.overlays.di.OverlaysEntryPoint
import kotlinx.coroutines.launch

/** Shared loaded-macro lifecycle for Smart, Simple and Advanced toolbars. */
abstract class LoadedMacroMenu(@StyleRes theme: Int? = null) : OverlayMenu(theme = theme) {
    private var runActive = false
    private var autoHideEnabled = false
    private var autoHideDelaySeconds = 60
    private var visible = false
    private var revealPending = false
    private val idleTimer by lazy { OverlayIdleTimer(lifecycleScope) { tuckMenu() } }

    override fun onCreate() {
        super.onCreate()
        val settings = EntryPoints.get(context.applicationContext, OverlaysEntryPoint::class.java).settingsRepository()
        lifecycleScope.launch {
            settings.isToolbarAutoHideEnabledFlow.collect { autoHideEnabled = it; updateIdleTimer() }
        }
        lifecycleScope.launch {
            settings.toolbarAutoHideDelaySecondsFlow.collect { autoHideDelaySeconds = it; updateIdleTimer() }
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        updateIdleTimer()
        idleTimer.restart()
    }

    override fun onResume() {
        super.onResume()
        if (revealPending || runActive) untuckMenu()
        revealPending = false
        updateIdleTimer()
    }

    override fun onStop() {
        visible = false
        updateIdleTimer()
        super.onStop()
    }

    protected fun setRunActive(active: Boolean) {
        if (runActive == active) return
        runActive = active
        if (active && isMenuTucked) untuckMenu()
        updateIdleTimer()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        idleTimer.restart()
    }

    override fun onMenuTuckedChanged(isTucked: Boolean) {
        super.onMenuTuckedChanged(isTucked)
        updateIdleTimer()
    }

    /** Reveal the loaded macro without restarting a run or discarding a child editor. */
    fun revealLoadedMenu() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) revealPending = true
        else untuckMenu()
        updateIdleTimer()
        idleTimer.restart()
    }

    private fun updateIdleTimer() = idleTimer.update(
        eligible = visible && !runActive && !isMenuTucked && autoHideEnabled,
        delayMillis = autoHideDelaySeconds.coerceAtLeast(1) * 1_000L,
    )
}
