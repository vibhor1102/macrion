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
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import io.github.vibhor1102.macrion.core.common.permissions.ui.PermissionsHost
import io.github.vibhor1102.macrion.core.common.quality.ui.AccessibilityTroubleshootingDialog
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Notification entry for an existing floating session. Home loading uses the shared ScenarioActivity flow. */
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
            LaunchedEffect(viewModel.loading, viewModel.hostConnected) {
                viewModel.beginAutomaticLoad()
            }
            LaunchedEffect(state.phase, ownsSession) {
                if (ownsSession && state.isLoaded) finishLoaded()
            }
            MacrionTheme {
                Scaffold(topBar = {
                    TopAppBar(title = { Text(viewModel.document?.draft?.name.orEmpty()) }, navigationIcon = {
                        IconButton(onClick = ::finish) {
                            Icon(painterResource(R.drawable.ic_back), stringResource(R.string.content_desc_back))
                        }
                    })
                }) { padding ->
                    Column(Modifier.fillMaxSize().padding(padding).padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        val preparing = viewModel.loading || !viewModel.hostConnected || loadState.isBusy
                        if (preparing) {
                            CircularProgressIndicator()
                            Text(stringResource(R.string.advanced_overlay_launcher_preparing))
                        }
                        viewModel.message?.let { Text(it) }
                        loadState.failure?.messageResource()?.let { Text(stringResource(it)) }
                        if (viewModel.notificationEntry && viewModel.hostConnected && !ownsSession)
                            Text(stringResource(R.string.advanced_overlay_launcher_stale_session))
                        if (state.isLoaded && !ownsSession)
                            Text(stringResource(R.string.overlay_macro_proof_other_macro))
                        if (!preparing && viewModel.canLoad(state)) TextButton(onClick = viewModel::beginLoad) {
                            Text(stringResource(R.string.advanced_overlay_retry))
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
