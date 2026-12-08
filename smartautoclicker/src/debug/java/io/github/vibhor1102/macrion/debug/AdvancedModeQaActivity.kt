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
package io.github.vibhor1102.macrion.debug

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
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
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedScript
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedTemplateProvider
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
 * Debug-only harness exercising real AccessibilityService, OS MediaProjection consent,
 * screen capture -> OpenCV NativeDetector match -> AccessibilityService.dispatchGesture tap,
 * stop/revocation behavior, and subsequent launch of a normal Simple scenario.
 */
@AndroidEntryPoint
class AdvancedModeQaActivity : ComponentActivity() {

    @Inject lateinit var localServiceConnection: LocalAccessibilityServiceConnection
    @Inject lateinit var advancedEngine: AdvancedEngine
    @Inject lateinit var advancedProjectRepository: AdvancedProjectRepository
    @Inject lateinit var advancedProjectImporter: AdvancedProjectImporter
    @Inject lateinit var dumbEngine: DumbEngine
    @Inject lateinit var dumbRepository: IDumbRepository

    private enum class ScriptMode { SINGLE_CAPTURE_TAP, LOOP_CAPTURE_TAP, SAVED_PROJECT }

    private data class PendingProjection(
        val mode: ScriptMode,
        val resultCode: Int,
        val data: Intent,
        val receivedAtMs: Long,
    )

    private lateinit var statusText: TextView
    private lateinit var targetBitmap: Bitmap
    private lateinit var targetView: ImageView

    private var requestedMode: ScriptMode = ScriptMode.SINGLE_CAPTURE_TAP
    private var pendingProjection: PendingProjection? = null
    private var tapCount: Int = 0
    private var lastTapUptimeMs: Long = 0L
    private var lastNormalLaunchOk: Boolean? = null
    private var lastImportSummary: String = "none"
    private var createdQaScenarioId: Long? = null

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result: ActivityResult ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            Log.i(TAG, "PROJECTION_GRANT_RECEIVED mode=$requestedMode resultCode=${result.resultCode}")
            pendingProjection = PendingProjection(
                mode = requestedMode,
                resultCode = result.resultCode,
                data = data,
                receivedAtMs = SystemClock.uptimeMillis(),
            )
            tryStartPendingProjection()
        } else {
            Log.w(TAG, "PROJECTION_GRANT_DENIED mode=$requestedMode resultCode=${result.resultCode}")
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
        Log.i(
            TAG,
            "ON_RESUME serviceStarted=${localServiceConnection.isServiceStarted()} " +
                "overlayGranted=${Settings.canDrawOverlays(this)} tapCount=$tapCount",
        )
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

        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(makeButton("QA Capture+Tap") {
            requestedMode = ScriptMode.SINGLE_CAPTURE_TAP
            requestProjectionConsent()
        })
        row1.addView(makeButton("QA Loop+Tap") {
            requestedMode = ScriptMode.LOOP_CAPTURE_TAP
            requestProjectionConsent()
        })
        row1.addView(makeButton("QA Project") {
            requestedMode = ScriptMode.SAVED_PROJECT
            requestProjectionConsent()
        })
        row1.addView(makeButton("QA Stop") {
            Log.i(TAG, "STOP_CLICKED tapCount=$tapCount engineState=${advancedEngine.state.value}")
            localServiceConnection.getLocalService()?.stopScenario()
            refreshStatus()
        })
        root.addView(row1)

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(makeButton("QA Normal") { launchNormalSimpleScenario() })
        row2.addView(makeButton("QA Overlay") { openOverlayConsentSettings() })
        row2.addView(makeButton("QA A11y") { openAccessibilityConsentSettings() })
        row2.addView(makeButton("QA Clean") { cleanupQaScenario() })
        root.addView(row2)

        val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row3.addView(makeButton("QA Import") { importQaZipProject() })
        root.addView(row3)

        statusText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            maxLines = 4
            setPadding(8, 12, 8, 12)
        }
        root.addView(statusText)

        val targetContainer = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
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
                lastTapUptimeMs = SystemClock.uptimeMillis()
                Log.i(TAG, "TARGET_TAPPED count=$tapCount uptimeMs=$lastTapUptimeMs")
                refreshStatus()
            }
        }
        targetContainer.addView(targetView)
        root.addView(targetContainer)

        setContentView(root)
    }

    private fun makeButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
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
                        Log.i(
                            TAG,
                            "ENGINE_STATE state=$state tapCount=$tapCount metrics=$metrics",
                        )
                        refreshStatus()
                    }
                }
                launch {
                    dumbEngine.isRunning.collect { running ->
                        Log.i(TAG, "DUMB_STATE running=$running initialized=${dumbEngine.isInitialized()}")
                        refreshStatus()
                    }
                }
            }
        }
    }

    private fun requestProjectionConsent() {
        val manager = getSystemService(MediaProjectionManager::class.java) ?: run {
            Log.e(TAG, "MediaProjectionManager unavailable")
            return
        }
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            manager.createScreenCaptureIntent()
        }
        Log.i(TAG, "REQUESTING_PROJECTION mode=$requestedMode")
        projectionLauncher.launch(intent)
    }

    private fun tryStartPendingProjection() {
        val pending = pendingProjection ?: return
        if (!hasWindowFocus()) return
        pendingProjection = null

        window.decorView.post {
            val localService = localServiceConnection.getLocalService() as? LocalService
            if (localService == null) {
                Log.e(TAG, "LAUNCH_ADVANCED_FAILED reason=LocalService_null")
                refreshStatus()
                return@post
            }

            if (pending.mode == ScriptMode.SAVED_PROJECT) {
                lifecycleScope.launch {
                    val settleDelayMs = SystemClock.uptimeMillis() - pending.receivedAtMs
                    val launched = localService.launchAdvancedProject(
                        resultCode = pending.resultCode,
                        data = pending.data,
                        projectId = QA_PROJECT_ID,
                        maxDurationMs = 20_000L,
                    )
                    Log.i(TAG, "LAUNCH_ADVANCED mode=${pending.mode} launched=$launched settleDelayMs=$settleDelayMs")
                    refreshStatus()
                }
                return@post
            }

            val script = when (pending.mode) {
                ScriptMode.SINGLE_CAPTURE_TAP -> AdvancedScript(
                    id = "qa_capture_match_tap",
                    name = "QA Capture Match Tap",
                    source = """
                        from macrion.examples import CAPTURE_MATCH_TAP_EXAMPLE
                        exec(compile(CAPTURE_MATCH_TAP_EXAMPLE, "capture_match_tap.py", "exec"), globals())
                    """.trimIndent(),
                )
                ScriptMode.LOOP_CAPTURE_TAP -> AdvancedScript(
                    id = "qa_loop_capture_match_tap",
                    name = "QA Loop Capture Match Tap",
                    source = """
                        while not macro.is_stopping:
                            macro.checkpoint()
                            with macro.screen.capture() as frame:
                                match = frame.find("target_button", similarity=0.85)
                                if match is not None:
                                    macro.log(f"Loop match at {match.click_point.x},{match.click_point.y} score={match.score:.2f}")
                                    match.tap()
                            macro.sleep(0.45)
                    """.trimIndent(),
                )
                ScriptMode.SAVED_PROJECT -> error("Handled above")
            }

            val settleDelayMs = SystemClock.uptimeMillis() - pending.receivedAtMs
            val templateProvider = AdvancedTemplateProvider { name ->
                if (name == "target_button") {
                    Bitmap.createBitmap(targetBitmap)
                } else {
                    null
                }
            }
            val dataDir = File(cacheDir, "qa_adv_data").apply { mkdirs() }
            val launched = localService.launchAdvancedScript(
                resultCode = pending.resultCode,
                data = pending.data,
                script = script.copy(dataDir = dataDir),
                templateProvider = templateProvider,
                maxDurationMs = if (pending.mode == ScriptMode.LOOP_CAPTURE_TAP) 30_000L else 15_000L,
            )
            Log.i(TAG, "LAUNCH_ADVANCED mode=${pending.mode} launched=$launched settleDelayMs=$settleDelayMs")
            refreshStatus()
        }
    }

    private fun launchNormalSimpleScenario() {
        lifecycleScope.launch {
            val localService = localServiceConnection.getLocalService()
            if (localService == null) {
                Log.e(TAG, "NORMAL_LAUNCH_FAILED reason=LocalService_null")
                lastNormalLaunchOk = false
                refreshStatus()
                return@launch
            }

            val scenarioId = withContext(Dispatchers.IO) { ensureQaDumbScenarioId() }
            val launched = localService.launchDumbScenario(scenarioId)
            lastNormalLaunchOk = launched
            Log.i(TAG, "NORMAL_LAUNCH scenarioId=$scenarioId launched=$launched")
            if (launched) {
                delay(700L)
                Log.i(
                    TAG,
                    "NORMAL_STATE loadedId=${localService.getDumbScenarioId()} " +
                        "dumbInitialized=${dumbEngine.isInitialized()} tapCount=$tapCount",
                )
            }
            refreshStatus()
        }
    }

    private suspend fun ensureQaDumbScenarioId(): Long {
        createdQaScenarioId?.let { id ->
            if (dumbRepository.getScenarioName(id) != null) return id
        }
        val existing = dumbRepository.scenarioOverviews.first().firstOrNull { it.name == QA_NORMAL_NAME }
        if (existing != null) {
            createdQaScenarioId = existing.id.databaseId
            return existing.id.databaseId
        }
        val tempScenarioId = Identifier(id = 1L, asTemporary = true)
        val scenario = DumbScenario(
            id = tempScenarioId,
            name = QA_NORMAL_NAME,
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
        val inserted = dumbRepository.scenarioOverviews.first().first { it.name == QA_NORMAL_NAME }
        createdQaScenarioId = inserted.id.databaseId
        return inserted.id.databaseId
    }

    private fun importQaZipProject() {
        lifecycleScope.launch {
            val zipFile = withContext(Dispatchers.IO) { createQaProjectZipArchive() }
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
                    "ok:${result.project.name}:${result.importedFileCount}f:${result.totalBytes}b"
                is AdvancedProjectImportResult.InvalidArchive -> "invalid:${result.message}"
                is AdvancedProjectImportResult.PermissionDenied -> "denied:${result.message}"
                is AdvancedProjectImportResult.Failed -> "failed:${result.message}"
            }
            Log.i(
                TAG,
                "IMPORT_RESULT result=$lastImportSummary engineActive=${advancedEngine.isActive()} tapCount=$tapCount",
            )
            refreshStatus()
        }
    }

    private fun createQaProjectZipArchive(): File {
        val pngBytes = ByteArrayOutputStream().use { out ->
            targetBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
        val helperSource = """
            def log_step(session, message):
                session.log(f"[helper] {message}")
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val entrySource = """
            import helpers

            count_file = macro.data_dir / "runs.txt"
            run_num = int(count_file.read_text().strip()) + 1 if count_file.exists() else 1
            count_file.write_text(str(run_num))
            with (macro.log_dir / "qa_run.log").open("a", encoding="utf-8") as log_file:
                log_file.write(f"run={run_num}\n")

            sleep_s = macro.setting("sleep_s", 0.45)
            helpers.log_step(macro, f"project_run={run_num}")
            while not macro.is_stopping:
                macro.checkpoint()
                with macro.screen.capture() as frame:
                    match = frame.find("templates/target.png", similarity=0.85)
                    if match is not None:
                        helpers.log_step(macro, f"project_match run={run_num} score={match.score:.2f}")
                        match.tap()
                macro.sleep(sleep_s)
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val manifestJson = """
            {"name":"QA Imported Zip Project","entryPoint":"bot/entry.py"}
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val settingsJson = """{"sleep_s": 0.45}""".toByteArray(Charsets.UTF_8)

        val zipFile = File(cacheDir, "qa_demo_project_import.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zip ->
            val entries = mapOf(
                "project.json" to manifestJson,
                "settings.json" to settingsJson,
                "helpers.py" to helperSource,
                "bot/entry.py" to entrySource,
                "templates/target.png" to pngBytes,
            )
            for ((path, content) in entries) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return zipFile
    }

    private fun cleanupQaScenario() {
        lifecycleScope.launch {
            localServiceConnection.getLocalService()?.stopScenario()
            delay(300L)
            val deleted = withContext(Dispatchers.IO) {
                val projectDeleted = advancedProjectRepository.deleteProject(QA_PROJECT_ID)
                val id = createdQaScenarioId
                    ?: dumbRepository.scenarioOverviews.first().firstOrNull { it.name == QA_NORMAL_NAME }?.id?.databaseId
                val scenarioDeletedId = if (id != null) {
                    dumbRepository.deleteDumbScenario(Identifier(databaseId = id))
                    createdQaScenarioId = null
                    id
                } else {
                    null
                }
                "scenarioId=$scenarioDeletedId,projectDeleted=$projectDeleted"
            }
            Log.i(TAG, "CLEANUP_DONE $deleted")
            refreshStatus()
        }
    }

    private fun openOverlayConsentSettings() {
        startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:$packageName".toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_HISTORY),
        )
    }

    private fun openAccessibilityConsentSettings() {
        startActivity(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_HISTORY),
        )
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
        statusText.text = buildString {
            appendLine("a11y=${localServiceConnection.isServiceStarted()} overlay=${Settings.canDrawOverlays(this@AdvancedModeQaActivity)}")
            appendLine("adv=$stateLabel taps=$tapCount imp=$lastImportSummary")
            append("dumbId=${service?.getDumbScenarioId()} dumbInit=${dumbEngine.isInitialized()} normalOk=$lastNormalLaunchOk")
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
            canvas.drawRect(half + 4f, half + 4f, sizePx - 14f, sizePx - 14f, paint)

            paint.color = Color.WHITE
            canvas.drawCircle(half, half, 18f, paint)
        }

    private companion object {
        const val TAG = "AdvancedModeQa"
        const val TARGET_SIZE_PX = 180
        const val QA_NORMAL_NAME = "QA Normal Simple"
        const val QA_PROJECT_ID = "qa_demo_project"
    }
}
