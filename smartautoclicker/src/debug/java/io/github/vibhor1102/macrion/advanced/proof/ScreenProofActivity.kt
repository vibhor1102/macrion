/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.proof

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Rect
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.Lifecycle
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroDocument
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import kotlin.math.roundToInt
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton

/** Controlled physical screen target for the host/worker capability proof. */
class ScreenProofActivity : ComponentActivity() {
    private val owner = Any()
    private val idleState = MutableStateFlow(PythonWorkerProofState())
    private var host by mutableStateOf<ScreenProofHostService?>(null)
    private var permissionPending by mutableStateOf(false)
    private var message by mutableStateOf<String?>(null)
    private var tapped by mutableStateOf(false)
    private var bound = false
    private var transferred = false
    private var loading by mutableStateOf(false)
    private var savedDocument by mutableStateOf<AdvancedMacroDocument?>(null)
    private var settingText by mutableStateOf("2")
    private var savingSetting by mutableStateOf(false)
    private val store by lazy { AdvancedMacroStore(File(filesDir, "advanced-macros-alpha")) }
    private var targetArea = Rect()
    private lateinit var readyBitmap: Bitmap
    private lateinit var doneBitmap: Bitmap

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            host = (binder as? ScreenProofHostService.LocalBinder)?.service
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            host = null
            transferred = false
            ScreenProofReservation.release(owner)
        }
    }

    private val projectionRequest = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        permissionPending = false
        val data = result.data
        val service = host
        if (result.resultCode != RESULT_OK || data == null) {
            message = getString(R.string.screen_proof_permission_denied)
            ScreenProofReservation.release(owner)
        } else if (service == null || targetArea.isEmpty || !ScreenProofReservation.isOwnedBy(owner)) {
            message = getString(R.string.screen_proof_reserved)
            ScreenProofReservation.release(owner)
        } else {
            transferred = true
            service.start(
                result.resultCode, data, readyBitmap, doneBitmap, Rect(targetArea),
                capturedDisplaySize(), owner,
                authored = savedDocument, store = if (savedDocument != null) store else null,
            )
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val pixels = (96 * resources.displayMetrics.density).roundToInt().coerceAtLeast(48)
        readyBitmap = screenProofPattern(pixels, done = false)
        doneBitmap = screenProofPattern(pixels, done = true)
        bound = bindService(Intent(this, ScreenProofHostService::class.java), connection, Context.BIND_AUTO_CREATE)
        intent.getStringExtra(EXTRA_MACRO_ID)?.let { id ->
            loading = true
            lifecycleScope.launch {
                try {
                    refreshSavedDocument(id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    message = "Unable to load the saved macro: ${error.message}"
                } finally {
                    loading = false
                }
            }
        }
        setContent {
            val state by (host?.state ?: idleState).collectAsStateWithLifecycle()
            val busy = permissionPending || state.isActive
            MacrionTheme {
                Scaffold(topBar = {
                    TopAppBar(
                        title = { Text(stringResource(if (savedDocument != null) R.string.saved_macro_proof_run else R.string.screen_proof_title)) },
                        navigationIcon = {
                            IconButton(onClick = ::finish) {
                                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.content_desc_back))
                            }
                        },
                    )
                }) { padding ->
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        userScrollEnabled = !busy,
                    ) {
                        item { Text(stringResource(if (savedDocument != null) R.string.saved_macro_proof_run_notice else R.string.screen_proof_description)) }
                        savedDocument?.let { document ->
                            item { Text(stringResource(R.string.saved_macro_proof_revision, document.revision)) }
                        }
                        item(key = "target") {
                            DisposableEffect(Unit) { onDispose { targetArea = Rect() } }
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Image(
                                    bitmap = (if (tapped) doneBitmap else readyBitmap).asImageBitmap(),
                                    contentDescription = stringResource(R.string.screen_proof_target),
                                    modifier = Modifier.size(96.dp)
                                        .onGloballyPositioned { coordinates ->
                                            val area = coordinates.boundsInWindow()
                                            val origin = IntArray(2)
                                            window.decorView.getLocationOnScreen(origin)
                                            targetArea = Rect(
                                                area.left.roundToInt() + origin[0], area.top.roundToInt() + origin[1],
                                                area.right.roundToInt() + origin[0], area.bottom.roundToInt() + origin[1],
                                            )
                                        }
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null,
                                            onClick = { tapped = true },
                                        ),
                                )
                                Text(stringResource(if (tapped) R.string.screen_proof_target_done else R.string.screen_proof_target_ready))
                            }
                        }
                        item { Text(stringResource(if (permissionPending) R.string.screen_proof_permission else state.status.screenLabel()), style = MaterialTheme.typography.titleMedium) }
                        if (loading) item { Text(stringResource(R.string.saved_macro_proof_loading)) }
                        message?.let { detail -> item { Text(detail) } }
                        if (savedDocument != null) item {
                            if (busy) {
                                Text(stringResource(R.string.saved_macro_proof_setting_value, settingText))
                            } else {
                                OutlinedTextField(
                                    value = settingText, onValueChange = { settingText = it },
                                    label = { Text(stringResource(R.string.saved_macro_proof_setting)) },
                                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                                    enabled = !savingSetting,
                                )
                                TextButton(onClick = ::saveSetting, enabled = !savingSetting) {
                                    Text(stringResource(R.string.saved_macro_proof_save_setting))
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { settingText = "0"; saveSetting() }, enabled = !savingSetting) {
                                    Text(stringResource(R.string.saved_macro_proof_zero_delay))
                                }
                                TextButton(onClick = { settingText = "4"; saveSetting() }, enabled = !savingSetting) {
                                    Text(stringResource(R.string.saved_macro_proof_four_delay))
                                }
                            }
                        }
                        item {
                            Button(onClick = ::startProof, enabled = !busy && !loading && host != null &&
                                (intent.getStringExtra(EXTRA_MACRO_ID) == null || savedDocument != null), modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.screen_proof_start))
                            }
                        }
                        item {
                            Button(onClick = { host?.stop() }, enabled = state.isActive, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.screen_proof_stop))
                            }
                        }
                        item { Text(stringResource(R.string.python_worker_proof_events), style = MaterialTheme.typography.titleSmall) }
                        item { SelectionContainer { Text(state.events.joinToString("\n"), style = MaterialTheme.typography.bodySmall) } }
                    }
                }
            }
        }
    }

    private fun startProof() {
        if (loading || permissionPending || host?.state?.value?.isActive == true) return
        val id = intent.getStringExtra(EXTRA_MACRO_ID)
        if (id == null) {
            requestCapture()
            return
        }
        loading = true
        lifecycleScope.launch {
            try {
                // Every Play gets the latest coherent revision. The host then keeps it fixed.
                refreshSavedDocument(id)
                requestCapture()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = "Unable to prepare the saved macro: ${error.message}"
            } finally { loading = false }
        }
    }

    private suspend fun refreshSavedDocument(id: String) {
        val document = withContext(Dispatchers.IO) { store.snapshot(id) }
        val images = withContext(Dispatchers.IO) {
            listOf("ready", "done").map { targetId ->
                val bytes = document.draft.imageTargets.first { it.id == targetId }.encodedImage
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                check(bounds.outWidth > 0 && bounds.outHeight > 0 &&
                    bounds.outWidth.toLong() * bounds.outHeight <= 4L * 1024 * 1024
                ) { "The saved target is invalid or too large for the screen proof." }
                checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
                    BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })) {
                    "The saved target cannot be decoded."
                }
            }
        }
        readyBitmap = images[0]
        doneBitmap = images[1]
        savedDocument = document
        settingText = (document.settingValues()["settle_seconds"] as? AdvancedSettingValue.DecimalValue)?.value?.toString() ?: "2"
    }

    private fun requestCapture() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val displayedPixels = (96 * resources.displayMetrics.density).roundToInt()
        if (targetArea.width() != displayedPixels || targetArea.height() != displayedPixels) {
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
        tapped = false
        transferred = false
        message = null
        permissionPending = true
        try {
            currentFocus?.clearFocus()
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(window.decorView.windowToken, 0)
            val manager = getSystemService(MediaProjectionManager::class.java)
            val request = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else manager.createScreenCaptureIntent()
            projectionRequest.launch(request)
        } catch (error: Exception) {
            permissionPending = false
            ScreenProofReservation.release(owner)
            message = getString(R.string.screen_proof_unavailable, error.message.orEmpty())
        }
    }

    private fun saveSetting() {
        val document = savedDocument ?: return
        val value = settingText.toDoubleOrNull()
        if (value == null || !value.isFinite() || value < 0 || value > 30) {
            message = getString(R.string.saved_macro_proof_setting_invalid)
            return
        }
        savingSetting = true
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    store.updateChosenValues(document.id, mapOf("settle_seconds" to AdvancedSettingValue.DecimalValue(value)))
                }
                message = getString(R.string.saved_macro_proof_setting_saved)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message = "Unable to save the setting: ${error.message}"
            } finally {
                savingSetting = false
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun capturedDisplaySize(): Point = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        windowManager.maximumWindowMetrics.bounds.let { Point(it.width(), it.height()) }
    } else Point().also { windowManager.defaultDisplay.getRealSize(it) }

    override fun onStop() {
        if (transferred && !permissionPending) host?.stop()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus && transferred && !permissionPending) host?.stop()
    }

    override fun onDestroy() {
        if (transferred) host?.stop() else ScreenProofReservation.release(owner)
        if (bound) unbindService(connection)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_MACRO_ID = "advanced.saved.macro.id"
    }
}

internal fun screenProofPattern(size: Int, done: Boolean): Bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also { bitmap ->
    val canvas = Canvas(bitmap)
    val paint = Paint().apply { isAntiAlias = false }
    val colors = if (done) intArrayOf(Color.BLUE, Color.YELLOW, Color.CYAN, Color.BLACK)
        else intArrayOf(Color.MAGENTA, Color.WHITE, Color.GREEN, Color.BLACK)
    for (row in 0 until 8) for (column in 0 until 8) {
        paint.color = colors[(row * 3 + column + (row * column) % 3) % colors.size]
        canvas.drawRect((column * size / 8).toFloat(), (row * size / 8).toFloat(), ((column + 1) * size / 8).toFloat(), ((row + 1) * size / 8).toFloat(), paint)
    }
}

private fun PythonWorkerProofStatus.screenLabel(): Int = when (this) {
    PythonWorkerProofStatus.IDLE -> R.string.python_worker_proof_idle
    PythonWorkerProofStatus.STARTING -> R.string.python_worker_proof_starting
    PythonWorkerProofStatus.RUNNING -> R.string.python_worker_proof_running
    PythonWorkerProofStatus.STOPPING -> R.string.python_worker_proof_stopping
    PythonWorkerProofStatus.COMPLETED -> R.string.python_worker_proof_completed
    PythonWorkerProofStatus.STOPPED -> R.string.python_worker_proof_stopped
    PythonWorkerProofStatus.ERROR -> R.string.python_worker_proof_failed
}
