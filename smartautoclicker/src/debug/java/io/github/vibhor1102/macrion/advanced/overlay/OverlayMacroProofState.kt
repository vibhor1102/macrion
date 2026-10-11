/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofState
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingDeclaration
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue

internal enum class OverlayMacroProofPhase { EMPTY, LOADING, LOADED, CLOSING, ERROR }

internal data class OverlayMacroProofState(
    val phase: OverlayMacroProofPhase = OverlayMacroProofPhase.EMPTY,
    val run: PythonWorkerProofState = PythonWorkerProofState(),
    val macroName: String = "",
    val macroId: String? = null,
    val sessionToken: String? = null,
    val revision: Long? = null,
    val settings: List<AdvancedSettingDeclaration> = emptyList(),
    val chosenValues: Map<String, AdvancedSettingValue> = emptyMap(),
    val showInputs: Boolean = false,
    val settingsSaving: Boolean = false,
    val settingsError: String? = null,
    val imageTargetNames: Map<String, String> = emptyMap(),
    val colorTargetNames: Map<String, String> = emptyMap(),
    val numberTargetNames: Map<String, String> = emptyMap(),
    val textTargetNames: Map<String, String> = emptyMap(),
    val imageCaptureBusy: Boolean = false,
    val editorOpen: Boolean = false,
    val switchingMacro: Boolean = false,
    val events: List<String> = emptyList(),
    val generalOverlay: Boolean = false,
    val targetVisible: Boolean = true,
    val targetAreaValid: Boolean = false,
) {
    val isLoaded: Boolean get() = phase == OverlayMacroProofPhase.LOADED
    val isRunning: Boolean get() = run.isActive
    val canPlay: Boolean get() = isLoaded && !isRunning && !switchingMacro && !settingsSaving && !imageCaptureBusy && !editorOpen && targetVisible && targetAreaValid
    val canCaptureTarget: Boolean get() = canPlay
    val canEditMacro: Boolean get() = isLoaded && !isRunning && !switchingMacro && !settingsSaving && !imageCaptureBusy && !editorOpen
}
