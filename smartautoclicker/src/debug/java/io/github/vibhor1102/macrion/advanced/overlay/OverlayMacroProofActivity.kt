/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.proof.PythonWorkerProofStatus
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofActivity
import io.github.vibhor1102.macrion.advanced.proof.ScreenProofReservation
import io.github.vibhor1102.macrion.advanced.proof.decodeScreenProofImages
import io.github.vibhor1102.macrion.advanced.proof.screenProofPattern
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/** A controlled target, independent of the foreground service's loaded overlay lifetime. */
class OverlayMacroProofActivity : ComponentActivity() {
    private val owner = Any()
    private val idleState = MutableStateFlow(OverlayMacroProofState())
    private val store by lazy { AdvancedMacroStore(File(filesDir, "advanced-macros-alpha")) }
    private val macroId: String get() = intent.getStringExtra(ScreenProofActivity.EXTRA_MACRO_ID).orEmpty()
    private val movingTarget: Boolean get() = intent.getBooleanExtra(EXTRA_MOVING_TARGET, false)
    private var host by mutableStateOf<OverlayMacroProofHostService?>(null)
    private var document by mutableStateOf<AdvancedMacroDocument?>(null)
    private var loading by mutableStateOf(true)
    private var permissionPending by mutableStateOf(false)
    private var message by mutableStateOf<String?>(null)
    private var tapped by mutableStateOf(false)
    private var targetPhase by mutableStateOf(0)
    private var readyBitmap by mutableStateOf<Bitmap?>(null)
    private var doneBitmap by mutableStateOf<Bitmap?>(null)
    private var targetArea = Rect()
    private var bound = false
    private var transferred = false
    private var resumed = false
    private val ownedBitmaps = mutableListOf<Bitmap>()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            host = (binder as? OverlayMacroProofHostService.LocalBinder)?.service
            syncTarget()
        }
        override fun onServiceDisconnected(name: ComponentName?) { host = null }
    }

    private val projectionRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        permissionPending = false
        val service = host
        val data = result.data
        val ready = readyBitmap
        val done = doneBitmap
        if (result.resultCode != RESULT_OK || data == null) {
            message = getString(R.string.screen_proof_permission_denied)
            ScreenProofReservation.release(owner)
        } else if (service == null || ready == null || done == null || targetArea.isEmpty ||
            !ScreenProofReservation.isOwnedBy(owner)) {
            message = getString(R.string.screen_proof_reserved)
            ScreenProofReservation.release(owner)
        } else {
            transferred = true
            service.load(result.resultCode, data, ready, done, Rect(targetArea), capturedDisplaySize(), owner, macroId, store)
            syncTarget()
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val pixels = (96 * resources.displayMetrics.density).roundToInt().coerceAtLeast(48)
        readyBitmap = screenProofPattern(pixels, false).also(ownedBitmaps::add)
        doneBitmap = screenProofPattern(pixels, true).also(ownedBitmaps::add)
        bound = bindService(Intent(this, OverlayMacroProofHostService::class.java), connection, Context.BIND_AUTO_CREATE)
        lifecycleScope.launch {
            try {
                require(macroId.isNotEmpty()) { "Open this proof from a saved macro." }
                val loaded = withContext(Dispatchers.IO) { store.snapshot(macroId) }
                if (!movingTarget) {
                    val images = withContext(Dispatchers.IO) { decodeScreenProofImages(loaded) }
                    ownedBitmaps += listOf(images.first, images.second)
                    readyBitmap = images.first
                    doneBitmap = images.second
                }
                // The moving canvas is a fixed test fixture. Authoring a smaller crop
                // must not replace and stretch the screen that crop was taken from.
                document = loaded
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = "Unable to load the saved target: ${error.message}"
            } finally { loading = false }
        }
        setContent {
            val state by (host?.state ?: idleState).collectAsStateWithLifecycle()
            LaunchedEffect(state.run.status) {
                if (state.run.status == PythonWorkerProofStatus.STARTING) resetTarget()
            }
            MacrionTheme {
                Scaffold(topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.overlay_macro_proof_title)) },
                        navigationIcon = {
                            IconButton(onClick = ::finish) {
                                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.content_desc_back))
                            }
                        },
                    )
                }) { padding ->
                    // Only the pattern moves; its permitted tap area stays fixed above the logs.
                    Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (movingTarget) {
                            Box(Modifier.fillMaxWidth().height(128.dp).onGloballyPositioned { coordinates ->
                                updateTargetArea(coordinates.boundsInWindow())
                            }) {
                                (if (targetPhase == 2) doneBitmap else readyBitmap)?.let { bitmap ->
                                    Image(bitmap.asImageBitmap(), stringResource(R.string.screen_proof_target),
                                        Modifier.size(96.dp)
                                            .align(if (targetPhase == 0) Alignment.CenterStart else Alignment.CenterEnd)
                                            .clickable(
                                                interactionSource = remember { MutableInteractionSource() },
                                                indication = null,
                                                onClick = { targetPhase = (targetPhase + 1).coerceAtMost(2) },
                                            ),
                                    )
                                }
                            }
                            Text(stringResource(when (targetPhase) {
                                0 -> R.string.moving_screen_proof_target_left
                                1 -> R.string.moving_screen_proof_target_right
                                else -> R.string.moving_screen_proof_target_done
                            }))
                        } else (if (tapped) doneBitmap else readyBitmap)?.let { bitmap ->
                            Image(bitmap.asImageBitmap(), stringResource(R.string.screen_proof_target),
                                Modifier.size(96.dp).onGloballyPositioned { coordinates ->
                                    updateTargetArea(coordinates.boundsInWindow())
                                }.clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null, onClick = { tapped = true },
                                ),
                            )
                        }
                        if (!movingTarget) {
                            Text(stringResource(if (tapped) R.string.screen_proof_target_done else R.string.screen_proof_target_ready))
                        }
                        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            item { Text(stringResource(if (movingTarget) R.string.moving_screen_proof_notice else R.string.overlay_macro_proof_notice)) }
                            item {
                                Text(stringResource(R.string.overlay_macro_proof_phase, state.phase.name, state.run.status.name),
                                    style = MaterialTheme.typography.titleMedium)
                                (state.revision ?: document?.revision)?.let {
                                    Text(stringResource(R.string.saved_macro_proof_revision, it))
                                }
                            }
                            if (loading) item { Text(stringResource(R.string.saved_macro_proof_loading)) }
                            message?.let { detail -> item { Text(detail) } }
                            if (state.macroId != null && state.macroId != macroId &&
                                state.phase != OverlayMacroProofPhase.EMPTY && state.phase != OverlayMacroProofPhase.ERROR) {
                                item { Text(stringResource(R.string.overlay_macro_proof_other_macro)) }
                            }
                            item {
                                Button(onClick = ::requestCapture,
                                    enabled = !loading && !permissionPending && document != null && host != null &&
                                        (state.phase == OverlayMacroProofPhase.EMPTY || state.phase == OverlayMacroProofPhase.ERROR),
                                    modifier = Modifier.fillMaxWidth()) {
                                    Text(stringResource(if (permissionPending) R.string.screen_proof_permission else R.string.overlay_macro_proof_load))
                                }
                                if (state.phase != OverlayMacroProofPhase.EMPTY && state.phase != OverlayMacroProofPhase.ERROR) {
                                    if (movingTarget) {
                                        TextButton(onClick = ::resetTarget, enabled = state.canPlay) {
                                            Text(stringResource(R.string.moving_screen_proof_reset))
                                        }
                                    }
                                    TextButton(onClick = { host?.close() }) {
                                        Text(stringResource(R.string.overlay_macro_proof_close))
                                    }
                                }
                            }
                            item { Text(stringResource(R.string.python_worker_proof_events), style = MaterialTheme.typography.titleSmall) }
                            item { SelectionContainer { Text((state.events + state.run.events).joinToString("\n"),
                                style = MaterialTheme.typography.bodySmall) } }
                        }
                    }
                }
            }
        }
    }

    private fun requestCapture() {
        if (loading || permissionPending || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val pixels = (96 * resources.displayMetrics.density).roundToInt()
        if (if (movingTarget) targetArea.width() < pixels || targetArea.height() < pixels
            else targetArea.width() != pixels || targetArea.height() != pixels) {
            message = getString(R.string.screen_proof_target_visible)
            return
        }
        if (!ScreenProofReservation.canStart(this)) {
            message = getString(R.string.screen_proof_preconditions)
            return
        }
        if (!ScreenProofReservation.tryAcquire(owner)) {
            message = getString(R.string.screen_proof_reserved)
            return
        }
        transferred = false
        resetTarget()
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

    private fun resetTarget() {
        tapped = false
        targetPhase = 0
    }

    private fun updateTargetArea(area: androidx.compose.ui.geometry.Rect) {
        val origin = IntArray(2)
        window.decorView.getLocationOnScreen(origin)
        targetArea = Rect(
            area.left.roundToInt() + origin[0], area.top.roundToInt() + origin[1],
            area.right.roundToInt() + origin[0], area.bottom.roundToInt() + origin[1],
        )
        syncTarget()
    }

    private fun syncTarget() {
        val service = host ?: return
        val current = service.state.value
        if (current.macroId == macroId || current.phase == OverlayMacroProofPhase.EMPTY || current.phase == OverlayMacroProofPhase.ERROR) {
            service.setTargetVisible(resumed)
            if (!targetArea.isEmpty) service.setTargetArea(targetArea)
        }
    }

    @Suppress("DEPRECATION")
    private fun capturedDisplaySize(): Point = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        windowManager.maximumWindowMetrics.bounds.let { Point(it.width(), it.height()) }
    } else Point().also { windowManager.defaultDisplay.getRealSize(it) }

    override fun onResume() { super.onResume(); resumed = true; syncTarget() }

    override fun onPause() {
        resumed = false
        if (host?.state?.value?.macroId == macroId) host?.setTargetVisible(false)
        super.onPause()
    }

    override fun onDestroy() {
        resumed = false
        if (host?.state?.value?.macroId == macroId) host?.setTargetVisible(false)
        if (!transferred) ScreenProofReservation.release(owner)
        if (bound) unbindService(connection)
        // The service owns copied images and the loaded session; unbinding does not unload it.
        super.onDestroy()
        ownedBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        ownedBitmaps.clear()
    }

    companion object {
        const val EXTRA_MOVING_TARGET = "io.github.vibhor1102.macrion.advanced.overlay.MOVING_TARGET"
    }
}
