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
import androidx.activity.viewModels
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofStatus
import io.github.vibhor1102.macrion.core.common.permissions.ui.PermissionsHost
import io.github.vibhor1102.macrion.core.common.quality.ui.AccessibilityTroubleshootingDialog
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Alpha launcher only: a loaded session belongs to the service after permission is transferred. */
@AndroidEntryPoint
class GeneralMacroOverlayActivity : ComponentActivity() {
    private val viewModel: AdvancedOverlayLauncherViewModel by viewModels()
    private val connectionOwner = Any()
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            (binder as? OverlayMacroProofHostService.LocalBinder)?.service?.let {
                viewModel.attachHost(connectionOwner, it, capturedDisplaySize())
            }
        }
        override fun onServiceDisconnected(name: ComponentName?) { viewModel.detachHost(connectionOwner) }
    }

    private val projectionRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        viewModel.projectionResult(result.resultCode, result.data, capturedDisplaySize())
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        bound = bindService(Intent(this, OverlayMacroProofHostService::class.java), connection, Context.BIND_AUTO_CREATE)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                viewModel.loadState.collect { state ->
                    if (state.stage == AdvancedOverlayLoadStage.READY_FOR_PROJECTION) requestCapture()
                }
            }
        }
        setContent {
            val state by viewModel.hostState.collectAsStateWithLifecycle()
            val loadState by viewModel.loadState.collectAsStateWithLifecycle()
            val ownsSession = viewModel.ownsSession(state)
            val authoring = viewModel.authoring
            LaunchedEffect(state.phase, state.sessionToken, loadState.stage, ownsSession) {
                if (viewModel.returnAfterLoad && ownsSession && state.isLoaded &&
                    loadState.stage == AdvancedOverlayLoadStage.LOADED) finishLoaded()
            }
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
                            Text(viewModel.document?.draft?.name.orEmpty(), style = MaterialTheme.typography.titleMedium)
                            Text(stringResource(if (authoring) R.string.alpha_overlay_launcher_notice
                                else R.string.general_overlay_proof_notice))
                            if (authoring) Text(stringResource(state.launcherStatus()))
                            else Text(stringResource(R.string.overlay_macro_proof_phase, state.phase.name, state.run.status.name))
                            if (viewModel.loading) Text(stringResource(R.string.saved_macro_proof_loading))
                            viewModel.message?.let { Text(it) }
                            loadState.failure?.messageResource()?.let { Text(stringResource(it)) }
                            if (viewModel.notificationEntry && viewModel.hostConnected && !ownsSession)
                                Text(stringResource(R.string.advanced_overlay_launcher_stale_session))
                            if (state.isLoaded && !ownsSession) Text(stringResource(R.string.overlay_macro_proof_other_macro))
                        }
                        item {
                            if (!viewModel.notificationEntry) Button(onClick = viewModel::beginLoad,
                                modifier = Modifier.fillMaxWidth(), enabled = viewModel.canLoad(state)) {
                                Text(stringResource(if (loadState.isBusy) R.string.advanced_overlay_launcher_preparing
                                    else R.string.overlay_macro_proof_load))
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
                            if (ownsSession && state.isLoaded) Button(onClick = ::finishLoaded,
                                modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.advanced_overlay_launcher_return))
                            }
                            if (ownsSession) TextButton(onClick = viewModel::closeSession) {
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
                PermissionsHost(viewModel.permissions)
                if (viewModel.showTroubleshooting) AccessibilityTroubleshootingDialog(viewModel::dismissTroubleshooting)
            }
        }
    }

    private fun requestCapture() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            !viewModel.reserveProjection(capturedDisplaySize())) return
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            projectionRequest.launch(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else manager.createScreenCaptureIntent())
        } catch (error: Exception) {
            viewModel.projectionUnavailable(error)
        }
    }

    private fun finishLoaded() {
        if (isFinishing) return
        setResult(RESULT_OK)
        finish()
    }

    @Suppress("DEPRECATION")
    private fun capturedDisplaySize(): Point = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        windowManager.maximumWindowMetrics.bounds.let { Point(it.width(), it.height()) }
    } else Point().also { windowManager.defaultDisplay.getRealSize(it) }

    override fun onDestroy() {
        viewModel.detachHost(connectionOwner)
        if (bound) unbindService(connection)
        super.onDestroy()
    }
}

private fun AdvancedOverlayLoadFailure.messageResource(): Int? = when (this) {
    AdvancedOverlayLoadFailure.PROJECTION_DENIED -> R.string.screen_proof_permission_denied
    AdvancedOverlayLoadFailure.RESERVED, AdvancedOverlayLoadFailure.OWNERSHIP_LOST,
    AdvancedOverlayLoadFailure.HOST_REJECTED -> R.string.screen_proof_reserved
    AdvancedOverlayLoadFailure.PREPARATION_FAILED, AdvancedOverlayLoadFailure.LOAD_FAILED -> null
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
