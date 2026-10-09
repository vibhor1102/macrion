/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.content.Intent
import android.graphics.Point
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import kotlinx.coroutines.flow.StateFlow

/** The bound host operations needed by the retained overlay launcher. */
internal interface AdvancedOverlayLauncherHost {
    val state: StateFlow<OverlayMacroProofState>

    fun loadGeneral(
        resultCode: Int,
        data: Intent,
        displaySize: Point,
        reservationOwner: Any,
        macroId: String,
        store: AdvancedMacroStore,
    ): Boolean

    fun close()
}
