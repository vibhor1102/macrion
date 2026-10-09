/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Point
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.navigation.AdvancedAlphaNavigation
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofReservation
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofStatus
import io.github.vibhor1102.macrion.advanced.source.AdvancedMacroEditorEntry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Alpha launcher only: a loaded session belongs to the service after permission is transferred. */
class GeneralMacroOverlayActivity : ComponentActivity() {
    private val owner = Any()
    private val idleState = MutableStateFlow(OverlayMacroProofState())
    private val store by lazy { AdvancedMacroStore(File(filesDir, "advanced-macros-alpha")) }
    private val macroId get() = intent.getStringExtra(AdvancedAlphaNavigation.EXTRA_MACRO_ID).orEmpty()
    private val authoring get() = intent.getBooleanExtra(AdvancedMacroEditorEntry.EXTRA_AUTHORING, false)
    private var host by mutableStateOf<OverlayMacroProofHostService?>(null)
    private var document by mutableStateOf<AdvancedMacroDocument?>(null)
    private var loading by mutableStateOf(true)
    private var permissionPending by mutableStateOf(false)
    private var message by mutableStateOf<String?>(null)
    private var bound = false
    private var transferred = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            host = (binder as? OverlayMacroProofHostService.LocalBinder)?.service
        }
        override fun onServiceDisconnected(name: ComponentName?) { host = null }
    }

    private val projectionRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        permissionPending = false
        val service = host
        val data = result.data
        if (result.resultCode != RESULT_OK || data == null) {
            ScreenProofReservation.release(owner)
            message = getString(R.string.screen_proof_permission_denied)
        } else if (service == null || !ScreenProofReservation.isOwnedBy(owner)) {
            ScreenProofReservation.release(owner)
            message = getString(R.string.screen_proof_reserved)
        } else {
            transferred = true
            service.loadGeneral(result.resultCode, data, capturedDisplaySize(), owner, macroId, store)
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        bound = bindService(Intent(this, OverlayMacroProofHostService::class.java), connection, Context.BIND_AUTO_CREATE)
        lifecycleScope.launch {
            try {
                require(macroId.isNotEmpty()) { "Open the alpha overlay from a saved macro." }
                document = withContext(Dispatchers.IO) { store.snapshot(macroId) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = "Unable to load this macro: ${error.message}"
            } finally { loading = false }
        }
        setContent {
            val state by (host?.state ?: idleState).collectAsStateWithLifecycle()
            val ownsSession = state.macroId == macroId && state.generalOverlay
            MacrionTheme {
                Scaffold(topBar = {
                    TopAppBar(title = { Text(stringResource(if (authoring) R.string.alpha_overlay_launcher_title
                        else R.string.general_overlay_proof_title)) }, navigationIcon = {
                        IconButton(onClick = ::finish) {
                            Icon(painterResource(R.drawable.ic_back), stringResource(R.string.content_desc_back))
                        }
                    })
                }) { padding ->
                    LazyColumn(Modifier.fillMaxSize().padding(padding).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        item {
                            Text(document?.draft?.name.orEmpty(), style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(if (authoring) R.string.alpha_overlay_launcher_notice
                                else R.string.general_overlay_proof_notice))
                            if (authoring) Text(stringResource(state.launcherStatus()))
                            else Text(stringResource(R.string.overlay_macro_proof_phase, state.phase.name, state.run.status.name))
                            if (loading) Text(stringResource(R.string.saved_macro_proof_loading))
                            message?.let { Text(it) }
                            if (state.isLoaded && !ownsSession) Text(stringResource(R.string.overlay_macro_proof_other_macro))
                        }
                        item {
                            Button(onClick = ::requestCapture, modifier = Modifier.fillMaxWidth(),
                                enabled = !loading && !permissionPending && document != null && host != null &&
                                    (state.phase == OverlayMacroProofPhase.EMPTY || state.phase == OverlayMacroProofPhase.ERROR)) {
                                Text(stringResource(if (permissionPending) R.string.screen_proof_permission else R.string.overlay_macro_proof_load))
                            }
                            if (!authoring) {
                                OutlinedButton(onClick = {
                                    startActivity(Intent(this@GeneralMacroOverlayActivity, GeneralGesturePlaygroundActivity::class.java)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.general_overlay_proof_playground))
                                }
                                OutlinedButton(onClick = {
                                    startActivity(Intent(this@GeneralMacroOverlayActivity, ColorScreenPlaygroundActivity::class.java)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.color_screen_playground_open))
                                }
                                OutlinedButton(onClick = {
                                    startActivity(Intent(this@GeneralMacroOverlayActivity, TextScreenPlaygroundActivity::class.java)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }, modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(R.string.text_screen_playground_open))
                                }
                            }
                            if (ownsSession) TextButton(onClick = { host?.close() }) {
                                Text(stringResource(R.string.overlay_macro_proof_close))
                            }
                        }
                        item {
                            Text(stringResource(if (authoring) R.string.alpha_overlay_launcher_messages
                                else R.string.python_worker_proof_events), style = MaterialTheme.typography.titleSmall)
                            SelectionContainer { Text((state.events + state.run.events).joinToString("\n"),
                                style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
            }
        }
    }

    private fun requestCapture() {
        if (loading || permissionPending || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (!ScreenProofReservation.canStart(this)) {
            message = getString(R.string.screen_proof_preconditions)
            return
        }
        if (!ScreenProofReservation.tryAcquire(owner, macroId)) {
            message = getString(R.string.screen_proof_reserved)
            return
        }
        transferred = false
        message = null
        permissionPending = true
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            projectionRequest.launch(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else manager.createScreenCaptureIntent())
        } catch (error: Exception) {
            permissionPending = false
            ScreenProofReservation.release(owner)
            message = getString(R.string.screen_proof_unavailable, error.message.orEmpty())
        }
    }

    @Suppress("DEPRECATION")
    private fun capturedDisplaySize(): Point = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        windowManager.maximumWindowMetrics.bounds.let { Point(it.width(), it.height()) }
    } else Point().also { windowManager.defaultDisplay.getRealSize(it) }

    override fun onDestroy() {
        if (!transferred) ScreenProofReservation.release(owner)
        if (bound) unbindService(connection)
        super.onDestroy()
    }
}

private fun OverlayMacroProofState.launcherStatus(): Int = when (phase) {
    OverlayMacroProofPhase.EMPTY -> R.string.alpha_overlay_launcher_empty
    OverlayMacroProofPhase.LOADING -> R.string.alpha_overlay_launcher_loading
    OverlayMacroProofPhase.CLOSING -> R.string.alpha_overlay_launcher_closing
    OverlayMacroProofPhase.ERROR -> R.string.alpha_overlay_launcher_error
    OverlayMacroProofPhase.LOADED -> when (run.status) {
        PythonWorkerProofStatus.IDLE -> R.string.alpha_overlay_launcher_ready
        PythonWorkerProofStatus.STARTING -> R.string.alpha_overlay_launcher_starting
        PythonWorkerProofStatus.RUNNING -> R.string.alpha_overlay_launcher_running
        PythonWorkerProofStatus.STOPPING -> R.string.alpha_overlay_launcher_stopping
        PythonWorkerProofStatus.COMPLETED -> R.string.alpha_overlay_launcher_completed
        PythonWorkerProofStatus.STOPPED -> R.string.alpha_overlay_launcher_stopped
        PythonWorkerProofStatus.ERROR -> R.string.alpha_overlay_launcher_error
    }
}
