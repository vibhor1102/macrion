/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Confirm window destruction before the proof releases capture and its session reservation. */
internal suspend fun OverlayManager.awaitEmptyForProof(timeoutMillis: Long) {
    if (isEmpty()) return

    val removed = withTimeoutOrNull(timeoutMillis) {
        backStackTopFlow.first { isEmpty() }
        // An empty stack's successful emission is null; it must not be confused with a timeout.
        true
    }
    check(removed == true) { "The live overlay has not confirmed removal." }
}
