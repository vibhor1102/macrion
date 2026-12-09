/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.qa

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import io.github.vibhor1102.macrion.core.advanced.engine.AdvancedEngine
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedExecutionState
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedProjectImportResult
import io.github.vibhor1102.macrion.core.advanced.project.AdvancedProjectImporter
import io.github.vibhor1102.macrion.core.advanced.project.AdvancedProjectRepository
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.core.session.domain.LocalAccessibilityServiceConnection
import io.github.vibhor1102.macrion.localservice.LocalService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject

/**
 * Internal non-exported activity bundled only in the test-only `qaMinified` variant to prove R8
 * preserves Chaquopy, AdvancedCapabilityBridge, saved project launch, Stop, and Simple playback
 * under real Android permissions.
 */
@AndroidEntryPoint
class MinifiedAdvancedQaActivity : ComponentActivity() {

    @Inject lateinit var localServiceConnection: LocalAccessibilityServiceConnection
    @Inject lateinit var advancedEngine: AdvancedEngine
    @Inject lateinit var advancedProjectRepository: AdvancedProjectRepository
    @Inject lateinit var advancedProjectImporter: AdvancedProjectImporter
    @Inject lateinit var dumbEngine: DumbEngine
    @Inject lateinit var dumbRepository: IDumbRepository

    private data class PendingProjection(
        val resultCode: Int,
        val data: Intent,
        val receivedAtMs: Long,
    )

    private lateinit var statusText: TextView
    private lateinit var targetBitmap: Bitmap
    private lateinit var targetView: ImageView
    private lateinit var colorSwatchView: View
    private lateinit var ocrBannerView: TextView
    private lateinit var textInputView: EditText

    private var pendingProjection: PendingProjection? = null
    private var tapCount: Int = 0
    private var lastImportSummary: String = "none"
    private var lastNormalLaunchOk: Boolean? = null
    private var createdQaScenarioId: Long? = null

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result: ActivityResult ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            Log.i(TAG, "PROJECTION_GRANT_RECEIVED")
            pendingProjection = PendingProjection(
                resultCode = result.resultCode,
                data = data,
                receivedAtMs = SystemClock.uptimeMillis(),
            )
            tryStartPendingProjection()
        } else {
            Log.w(TAG, "PROJECTION_GRANT_DENIED resultCode=${result.resultCode}")
        }
        refreshStatus()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        targetBitmap = createDistinctTargetBitmap(TARGET_SIZE_PX)
        buildLayout()
        observeStates()
    }

    override fun onResume() {
        super.onResume()
        tryStartPendingProjection()
        refreshStatus()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) tryStartPendingProjection()
    }

    private fun buildLayout() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(24, 26, 32))
            setPadding(32, 136, 32, 96)
        }

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(makeButton(BTN_PROJECT_ID, "Run Project") { importAndLaunchProject() })
        row.addView(makeButton(BTN_STOP_ID, "Stop") {
            Log.i(TAG, "STOP_CLICKED tapCount=$tapCount engineState=${advancedEngine.state.value}")
            localServiceConnection.getLocalService()?.stopScenario()
            refreshStatus()
        })
        row.addView(makeButton(BTN_SIMPLE_ID, "Run Simple") { launchSimpleScenario() })
        row.addView(makeButton(BTN_CLEAN_ID, "Clean") { cleanupFixtures() })
        root.addView(row)

        statusText = TextView(this).apply {
            id = STATUS_VIEW_ID
            setTextColor(Color.WHITE)
            textSize = 12f
            maxLines = 5
            setPadding(8, 12, 8, 12)
        }
        root.addView(statusText)

        val targetContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        textInputView = EditText(this).apply {
            id = INPUT_VIEW_ID
            hint = "QA Input"
            isSingleLine = true
            showSoftInputOnFocus = false
            imeOptions = EditorInfo.IME_ACTION_DONE
            textSize = 15f
            setTextColor(Color.BLACK)
            setHintTextColor(Color.DKGRAY)
            setBackgroundColor(Color.WHITE)
            setPadding(24, 14, 24, 14)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = 16
            }
        }
        ocrBannerView = TextView(this).apply {
            text = "CLAIM 42.5"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.WHITE)
            setPadding(36, 24, 36, 24)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = 20
            }
        }
        colorSwatchView = View(this).apply {
            setBackgroundColor(Color.rgb(46, 175, 80))
            layoutParams = LinearLayout.LayoutParams(180, 96).apply {
                bottomMargin = 20
            }
        }
        targetView = ImageView(this).apply {
            setImageBitmap(targetBitmap)
            scaleType = ImageView.ScaleType.FIT_XY
            isClickable = true
            isFocusable = true
            contentDescription = "qa_target_button"
            layoutParams = LinearLayout.LayoutParams(TARGET_SIZE_PX, TARGET_SIZE_PX)
            setOnClickListener {
                tapCount++
                Log.i(TAG, "TARGET_TAPPED count=$tapCount")
                refreshStatus()
            }
        }
        targetContainer.addView(textInputView)
        targetContainer.addView(ocrBannerView)
        targetContainer.addView(colorSwatchView)
        targetContainer.addView(targetView)
        root.addView(targetContainer)
        setContentView(root)
    }

    private fun makeButton(viewId: Int, label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            id = viewId
            text = label
            textSize = 10f
            isAllCaps = false
            setPadding(8, 8, 8, 8)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onClick() }
        }

    private fun observeStates() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    advancedEngine.state.collect { state ->
                        val metrics = advancedEngine.getLastMetrics()
                        Log.i(TAG, "ENGINE_STATE state=$state tapCount=$tapCount stopMs=${metrics?.stopDurationMs}")
                        refreshStatus()
                    }
                }
                launch {
                    dumbEngine.isRunning.collect {
                        refreshStatus()
                    }
                }
                launch {
                    while (true) {
                        refreshStatus()
                        delay(250L)
                    }
                }
            }
        }
    }

    private fun importAndLaunchProject() {
        val colorRect = screenRectOf(colorSwatchView, insetPx = 4)
        val ocrRect = screenRectOf(ocrBannerView)
        textInputView.setText("")
        tapCount = 0
        lifecycleScope.launch {
            val zipFile = withContext(Dispatchers.IO) { createQaProjectZipArchive(colorRect, ocrRect) }
            val result = try {
                advancedProjectImporter.importZipFromUri(
                    projectId = QA_PROJECT_ID,
                    uri = zipFile.toUri(),
                    replaceExistingFiles = true,
                )
            } finally {
                withContext(Dispatchers.IO) { zipFile.delete() }
            }
            lastImportSummary = when (result) {
                is AdvancedProjectImportResult.Success ->
                    "ok:${result.importedFileCount}f:${result.totalBytes}b"
                is AdvancedProjectImportResult.InvalidArchive -> "invalid:${result.message}"
                is AdvancedProjectImportResult.PermissionDenied -> "denied:${result.message}"
                is AdvancedProjectImportResult.Failed -> "failed:${result.message}"
            }
            val importedIdle = advancedEngine.isIdle()
            Log.i(TAG, "IMPORT_DONE summary=$lastImportSummary engineIdle=$importedIdle")
            refreshStatus()
            if (result is AdvancedProjectImportResult.Success && importedIdle) {
                requestProjectionConsent()
            }
        }
    }

    private fun requestProjectionConsent() {
        val manager = getSystemService(MediaProjectionManager::class.java) ?: return
        textInputView.requestFocus()
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        Log.i(TAG, "PROJECTION_REQUESTED")
        projectionLauncher.launch(intent)
    }

    private fun tryStartPendingProjection() {
        val pending = pendingProjection ?: return
        if (!hasWindowFocus()) return
        pendingProjection = null

        window.decorView.post {
            val localService = localServiceConnection.getLocalService() as? LocalService ?: return@post
            textInputView.requestFocus()
            lifecycleScope.launch {
                val settleDelayMs = SystemClock.uptimeMillis() - pending.receivedAtMs
                val launched = localService.launchAdvancedProject(
                    resultCode = pending.resultCode,
                    data = pending.data,
                    projectId = QA_PROJECT_ID,
                    maxDurationMs = 20_000L,
                )
                Log.i(TAG, "LAUNCH_PROJECT launched=$launched settleDelayMs=$settleDelayMs")
                refreshStatus()
            }
        }
    }

    private fun launchSimpleScenario() {
        lifecycleScope.launch {
            val localService = localServiceConnection.getLocalService()
            if (localService == null) {
                lastNormalLaunchOk = false
                refreshStatus()
                return@launch
            }
            val scenarioId = withContext(Dispatchers.IO) { ensureQaDumbScenarioId() }
            val launched = localService.launchDumbScenario(scenarioId)
            lastNormalLaunchOk = launched
            Log.i(TAG, "SIMPLE_LAUNCH scenarioId=$scenarioId launched=$launched")
            if (launched) {
                delay(700L)
                Log.i(
                    TAG,
                    "SIMPLE_STATE loadedId=${localService.getDumbScenarioId()} dumbInit=${dumbEngine.isInitialized()}",
                )
            }
            refreshStatus()
        }
    }

    private fun cleanupFixtures() {
        lifecycleScope.launch {
            localServiceConnection.getLocalService()?.stopScenario()
            delay(300L)
            withContext(Dispatchers.IO) {
                advancedProjectRepository.deleteProject(QA_PROJECT_ID)
                val scenarioId = createdQaScenarioId
                    ?: dumbRepository.scenarioOverviews.first().firstOrNull { it.name == QA_SIMPLE_NAME }?.id?.databaseId
                if (scenarioId != null) {
                    dumbRepository.deleteDumbScenario(Identifier(databaseId = scenarioId))
                    createdQaScenarioId = null
                }
            }
            lastImportSummary = "cleaned"
            lastNormalLaunchOk = null
            refreshStatus()
        }
    }

    private suspend fun ensureQaDumbScenarioId(): Long {
        createdQaScenarioId?.let { id ->
            if (dumbRepository.getScenarioName(id) != null) return id
        }
        dumbRepository.scenarioOverviews.first()
            .firstOrNull { it.name == QA_SIMPLE_NAME }
            ?.let { existing ->
                createdQaScenarioId = existing.id.databaseId
                return existing.id.databaseId
            }
        val tempScenarioId = Identifier(id = 1L, asTemporary = true)
        val scenario = DumbScenario(
            id = tempScenarioId,
            name = QA_SIMPLE_NAME,
            dumbActions = listOf(
                DumbAction.DumbPause(
                    id = Identifier(id = 2L, asTemporary = true),
                    scenarioId = tempScenarioId,
                    name = "QA Pause",
                    pauseDurationMs = 100L,
                ),
            ),
            repeatCount = 1,
            isRepeatInfinite = false,
            maxDurationMin = 1,
            isDurationInfinite = true,
            randomize = false,
        )
        dumbRepository.addDumbScenario(scenario)
        val inserted = dumbRepository.scenarioOverviews.first().first { it.name == QA_SIMPLE_NAME }
        createdQaScenarioId = inserted.id.databaseId
        return inserted.id.databaseId
    }

    private fun screenRectOf(view: View, insetPx: Int = 0): Rect {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val left = loc[0] + insetPx
        val top = loc[1] + insetPx
        val right = (loc[0] + view.width - insetPx).coerceAtLeast(left + 1)
        val bottom = (loc[1] + view.height - insetPx).coerceAtLeast(top + 1)
        return Rect(left, top, right, bottom)
    }

    private fun createQaProjectZipArchive(colorRect: Rect, ocrRect: Rect): File {
        val pngBytes = ByteArrayOutputStream().use { out ->
            targetBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
        val missingBitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.MAGENTA)
        }
        val missingBytes = ByteArrayOutputStream().use { out ->
            missingBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }.also { missingBitmap.recycle() }

        val helperSource = """
            def check_scene(frame, color_bounds, ocr_bounds):
                missing_hit, target_hit = frame.find_all(
                    ["templates/missing.png", "templates/target.png"],
                    similarity=0.85,
                )
                assert missing_hit is None
                color_hit = frame.find_color("#2EAF50", region=color_bounds, tolerance=8)
                assert color_hit is not None
                text_hit = frame.find_text("CLAIM", region=ocr_bounds, similarity=0.80)
                assert text_hit is not None
                saved_path = frame.save("diag/qa_shot.png", location="log")
                assert saved_path.is_file() and saved_path.stat().st_size > 0
                return target_hit
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val entrySource = """
            import macrion
            import helpers

            cr = macro.setting("color_roi")
            oroi = macro.setting("ocr_roi")
            color_roi = macrion.Bounds(cr[0], cr[1], cr[2], cr[3])
            ocr_roi = macrion.Bounds(oroi[0], oroi[1], oroi[2], oroi[3])

            ran = False
            while not macro.is_stopping:
                macro.checkpoint()
                if not ran:
                    wrote = macro.touch.set_text("Minified ✓", submit=False)
                    with macro.screen.capture() as frame:
                        hit = helpers.check_scene(frame, color_roi, ocr_roi)
                    assert wrote is True
                    assert hit is not None
                    hit.tap()
                    macro.log("minified_qa_verified")
                    ran = True
                macro.sleep(0.25)
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val manifestJson = """
            {"name":"QA Minified Project","entryPoint":"bot/entry.py"}
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val settingsJson = """
            {
              "color_roi":[${colorRect.left},${colorRect.top},${colorRect.right},${colorRect.bottom}],
              "ocr_roi":[${ocrRect.left},${ocrRect.top},${ocrRect.right},${ocrRect.bottom}]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val zipFile = File.createTempFile("qa_minified_proj_", ".zip", cacheDir)
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            fun addEntry(name: String, bytes: ByteArray) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
            addEntry("project.json", manifestJson)
            addEntry("settings.json", settingsJson)
            addEntry("helpers.py", helperSource)
            addEntry("bot/entry.py", entrySource)
            addEntry("templates/target.png", pngBytes)
            addEntry("templates/missing.png", missingBytes)
        }
        return zipFile
    }

    private fun refreshStatus() {
        val service = localServiceConnection.getLocalService()
        val stateLabel = when (val st = advancedEngine.state.value) {
            AdvancedExecutionState.Idle -> "Idle"
            is AdvancedExecutionState.Starting -> "Starting(${st.runId})"
            is AdvancedExecutionState.Running -> "Running(${st.runId})"
            is AdvancedExecutionState.Stopping -> "Stopping(${st.reason})"
            is AdvancedExecutionState.Completed -> "Completed"
            is AdvancedExecutionState.Stopped -> "Stopped(${st.reason})"
            is AdvancedExecutionState.Failed -> "Failed(${st.error::class.simpleName})"
        }
        val shotOk = File(noBackupFilesDir, "advanced_logs/$QA_PROJECT_ID/frames/diag/qa_shot.png").let {
            it.isFile && it.length() > 0L
        }
        val textOk = textInputView.text?.toString() == QA_TEXT_SAMPLE
        val metrics = advancedEngine.getLastMetrics()
        statusText.text = buildString {
            appendLine(
                "a11y=${localServiceConnection.isServiceStarted()} overlay=${Settings.canDrawOverlays(this@MinifiedAdvancedQaActivity)}",
            )
            appendLine(
                "adv=$stateLabel imp=$lastImportSummary taps=$tapCount textOk=$textOk shotOk=$shotOk stopMs=${metrics?.stopDurationMs}",
            )
            append(
                "simpleOk=$lastNormalLaunchOk dumbId=${service?.getDumbScenarioId()} dumbInit=${dumbEngine.isInitialized()}",
            )
        }
    }

    private fun createDistinctTargetBitmap(sizePx: Int): Bitmap =
        Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).apply {
            val canvas = Canvas(this)
            val paint = Paint()
            paint.color = Color.rgb(18, 22, 28)
            canvas.drawRect(0f, 0f, sizePx.toFloat(), sizePx.toFloat(), paint)

            val half = sizePx / 2f
            paint.color = Color.rgb(245, 72, 66)
            canvas.drawRect(14f, 14f, half - 4f, half - 4f, paint)
            paint.color = Color.rgb(46, 204, 113)
            canvas.drawRect(half + 4f, 14f, sizePx - 14f, half - 4f, paint)
            paint.color = Color.rgb(52, 152, 219)
            canvas.drawRect(14f, half + 4f, half - 4f, sizePx - 14f, paint)
            paint.color = Color.rgb(241, 196, 15)
            canvas.drawRect(half + 4f, half + 4f, sizePx - 14f, sizePx - 4f, paint)

            paint.color = Color.WHITE
            canvas.drawCircle(half, half, 18f, paint)
        }

    companion object {
        private const val TAG = "MinifiedAdvancedQa"
        private const val TARGET_SIZE_PX = 180
        private const val QA_PROJECT_ID = "qa_minified_project"
        private const val QA_SIMPLE_NAME = "QA Minified Simple"
        private const val QA_TEXT_SAMPLE = "Minified ✓"

        const val STATUS_VIEW_ID = 0x51A00010
        const val INPUT_VIEW_ID = 0x51A00011
        const val BTN_PROJECT_ID = 0x51A00001
        const val BTN_STOP_ID = 0x51A00002
        const val BTN_SIMPLE_ID = 0x51A00003
        const val BTN_CLEAN_ID = 0x51A00004
    }
}
