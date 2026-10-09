/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.content.Context
import dagger.hilt.EntryPoint
import dagger.hilt.EntryPoints
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.github.vibhor1102.macrion.core.common.accessibility.domain.LocalAccessibilityServiceConnection
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class ScreenProofReservationState(val reserved: Boolean = false, val macroId: String? = null) {
    fun canDeleteMacro(id: String): Boolean = !reserved || (macroId != null && macroId != id)
}

/** A diagnostic capture owner must not share the recorder or gesture stream with a loaded scenario. */
internal object ScreenProofReservation {
    private var owner: Any? = null
    private val mutableState = MutableStateFlow(ScreenProofReservationState())
    val state = mutableState.asStateFlow()

    @Synchronized
    fun tryAcquire(candidate: Any, macroId: String? = null): Boolean {
        if (owner != null) return false
        owner = candidate
        mutableState.value = ScreenProofReservationState(reserved = true, macroId = macroId)
        return true
    }

    @Synchronized
    fun release(candidate: Any) {
        if (owner === candidate) {
            owner = null
            mutableState.value = ScreenProofReservationState()
        }
    }

    /** A pending load owns the same files as a loaded macro. Keep deletion atomic with acquisition. */
    @Synchronized
    fun <T> withMacroDeletionAllowed(id: String, operation: () -> T): T {
        check(mutableState.value.canDeleteMacro(id)) { "Close the loaded overlay before deleting this macro." }
        return operation()
    }

    @Synchronized
    fun isReserved(): Boolean = owner != null

    @Synchronized
    fun isOwnedBy(candidate: Any): Boolean = owner === candidate

    fun canStart(context: Context): Boolean = unavailableReason(context) == null

    fun unavailableReason(context: Context, ignoreReservation: Boolean = false): String? {
        if (!ignoreReservation && isReserved()) return "Another screen proof is using capture."
        val dependencies = EntryPoints.get(context.applicationContext, ScreenProofEntryPoint::class.java)
        if (!dependencies.accessibilityConnection().isServiceStarted()) {
            return "Enable Macrion's accessibility service before starting this proof."
        }
        if (!dependencies.overlays().isEmpty() || dependencies.dumbEngine().isInitialized() ||
            dependencies.smartProcessing().getScenarioId() != null ||
            !dependencies.smartProcessing().isFullyStopped()
        ) {
            return "Stop and close the loaded scenario before starting this proof."
        }
        return null
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface ScreenProofEntryPoint {
    fun accessibilityConnection(): LocalAccessibilityServiceConnection
    fun overlays(): OverlayManager
    fun dumbEngine(): DumbEngine
    fun smartProcessing(): SmartProcessingRepository
}
