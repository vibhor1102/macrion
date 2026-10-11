/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.overlays.menu

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Only an idle, visible, expanded toolbar can auto-hide. State refreshes do not extend its deadline. */
internal class OverlayIdleTimer(private val scope: CoroutineScope, private val onTimeout: () -> Unit) {
    private var job: Job? = null
    private var eligible = false
    private var delayMillis = 60_000L

    fun update(eligible: Boolean, delayMillis: Long) {
        if (this.eligible == eligible && this.delayMillis == delayMillis) return
        this.eligible = eligible
        this.delayMillis = delayMillis
        restart()
    }

    fun restart() {
        job?.cancel()
        job = if (eligible) scope.launch {
            delay(delayMillis)
            onTimeout()
        } else null
    }
}
