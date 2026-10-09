/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.app.Application
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import io.github.vibhor1102.macrion.advanced.overlay.GeneralMacroOverlayActivity
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofActivity
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Native authoring entry. Runtime diagnostics retain their separate proof activities. */
class AdvancedMacroEditorActivity : ComponentActivity() {
    private val viewModel: AdvancedMacroEditorViewModel by viewModels()
    private val overlayLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Refresh only after the launched overlay returns, never merely on rotation or foregrounding.
        viewModel.refreshAfterOverlay()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            MacrionTheme {
                AdvancedMacroEditorScreen(
                    session = viewModel.session,
                    analysisService = viewModel.analysisService,
                    onClose = ::finish,
                    onRun = ::openOverlay,
                    onCapture = ::openOverlay,
                    uiState = viewModel.uiState,
                )
            }
        }
    }

    private fun openOverlay(id: String) {
        overlayLauncher.launch(Intent(this, GeneralMacroOverlayActivity::class.java)
            .putExtra(ScreenProofActivity.EXTRA_MACRO_ID, id)
            .putExtra(AdvancedMacroEditorEntry.EXTRA_AUTHORING, true))
    }
}

internal class AdvancedMacroEditorViewModel(application: Application, state: SavedStateHandle) :
    AndroidViewModel(application) {
    private val macroId = requireNotNull(state.get<String>(AdvancedMacroEditorEntry.EXTRA_MACRO_ID))
    private val store = AdvancedMacroStore(File(application.filesDir, "advanced-macros-alpha"))
    val analysisService = PythonSourceAnalyzer(application)
    val uiState = AdvancedMacroEditorUiState()
    val session = AdvancedMacroEditorSession(store, macroId, analysisService, viewModelScope)

    fun refreshAfterOverlay() {
        val current = session.state.value
        if (current.document != null && !current.busy && !current.dirty &&
            uiState.child == null && current.sourceState?.isApplying != true) session.reloadDiscardingDraft()
    }

    override fun onCleared() {
        // The scope outlives this ViewModel only long enough to drain accepted disk publication.
        val cleanupJob = SupervisorJob()
        CoroutineScope(Dispatchers.Main.immediate + cleanupJob).launch {
            try { session.closeAndDrain() } finally { cleanupJob.complete() }
        }
    }
}
