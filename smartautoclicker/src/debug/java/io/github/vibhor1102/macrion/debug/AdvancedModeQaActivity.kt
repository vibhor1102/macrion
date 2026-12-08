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

    private enum class ScriptMode { SINGLE_CAPTURE_TAP, LOOP_CAPTURE_TAP, SAVED_PROJECT, FOCUS_TEXT_AND_STOP }

    private data class PendingProjection(
        val mode: ScriptMode,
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
            Log.i(
                TAG,
                "STOP_CLICKED tapCount=$tapCount textMatches=${textInputView.text?.toString() == QA_TEXT_SAMPLE} " +
                    "engineState=${advancedEngine.state.value}",
            )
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
        row3.addView(makeButton("QA Text") {
            textInputView.setText("")
            textInputView.requestFocus()
            requestedMode = ScriptMode.FOCUS_TEXT_AND_STOP
            requestProjectionConsent()
        })
        root.addView(row3)

        statusText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            maxLines = 4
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
                bottomMargin = 28
            }
        }
        colorSwatchView = View(this).apply {
            setBackgroundColor(Color.rgb(46, 175, 80))
            layoutParams = LinearLayout.LayoutParams(180, 96).apply {
                bottomMargin = 28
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
                lastTapUptimeMs = SystemClock.uptimeMillis()
                Log.i(TAG, "TARGET_TAPPED count=$tapCount uptimeMs=$lastTapUptimeMs")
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
                            "ENGINE_STATE state=$state tapCount=$tapCount " +
                                "textMatches=${textInputView.text?.toString() == QA_TEXT_SAMPLE} " +
                                "textLen=${textInputView.text?.length ?: 0} stopMs=${metrics?.stopDurationMs} metrics=$metrics",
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
                ScriptMode.FOCUS_TEXT_AND_STOP -> {
                    textInputView.requestFocus()
                    AdvancedScript(
                        id = "qa_focus_text_and_stop",
                        name = "QA Focus Text And Stop",
                        source = """
                            wrote = macro.touch.set_text("Café 日本語 🎉", submit=False)
                            macro.log(f"set_text ok={wrote}")
                            if wrote:
                                with macro.screen.capture() as frame:
                                    hit = frame.find("target_button", similarity=0.85)
                                    if hit is not None:
                                        hit.tap()
                            while not macro.is_stopping:
                                macro.checkpoint()
                                macro.sleep(0.3)
                        """.trimIndent(),
                    )
                }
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

    private fun screenRectOf(view: View, insetPx: Int = 0): Rect {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val left = loc[0] + insetPx
        val top = loc[1] + insetPx
        val right = (loc[0] + view.width - insetPx).coerceAtLeast(left + 1)
        val bottom = (loc[1] + view.height - insetPx).coerceAtLeast(top + 1)
        return Rect(left, top, right, bottom)
    }

    private fun importQaZipProject() {
        val colorRect = screenRectOf(colorSwatchView, insetPx = 4)
        val ocrRect = screenRectOf(ocrBannerView)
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

    private fun createQaProjectZipArchive(colorRect: Rect, ocrRect: Rect): File {
        val pngBytes = ByteArrayOutputStream().use { out ->
            targetBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
        val missingBitmap = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.MAGENTA)
        }
        val missingBytes = ByteArrayOutputStream().use { out ->
            missingBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }.also { missingBitmap.recycle() }
        val helperSource = """
            def log_step(session, message):
                session.log(f"[helper] {message}")
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val entrySource = """
            import time
            import macrion
            import helpers

            count_file = macro.data_dir / "runs.txt"
            run_num = int(count_file.read_text().strip()) + 1 if count_file.exists() else 1
            count_file.write_text(str(run_num))

            sleep_s = macro.setting("sleep_s", 0.45)
            cr = macro.setting("color_roi")
            oroi = macro.setting("ocr_roi")
            color_roi = macrion.Bounds(cr[0], cr[1], cr[2], cr[3])
            ocr_roi = macrion.Bounds(oroi[0], oroi[1], oroi[2], oroi[3])
            helpers.log_step(macro, f"project_run={run_num}")

            probed = False
            while not macro.is_stopping:
                macro.checkpoint()
                with macro.screen.capture() as frame:
                    t0 = time.monotonic()
                    missing_hit, target_hit = frame.find_all(
                        ["templates/missing.png", "templates/target.png"],
                        similarity=0.85,
                    )
                    batch_ms = (time.monotonic() - t0) * 1000.0
                    assert missing_hit is None, "unexpected match for missing template"

                    t1 = time.monotonic()
                    color_hit = frame.find_color("#2EAF50", region=color_roi, tolerance=8)
                    mismatch_color = frame.find_color("#FF00FF", region=color_roi, tolerance=5)
                    color_ms = (time.monotonic() - t1) * 1000.0
                    assert color_hit is not None, "expected swatch color match"
                    assert mismatch_color is None, "unexpected mismatch color hit"

                    if not probed:
                        t2 = time.monotonic()
                        text_hit = frame.find_text("CLAIM", region=ocr_roi, similarity=0.80)
                        ocr_text_ms = (time.monotonic() - t2) * 1000.0

                        t2b = time.monotonic()
                        warm_text_hit = frame.find_text("42.5", region=ocr_roi, similarity=0.80)
                        warm_text_ms = (time.monotonic() - t2b) * 1000.0

                        t3 = time.monotonic()
                        read_res = frame.read_text(region=ocr_roi)
                        ocr_read_ms = (time.monotonic() - t3) * 1000.0

                        t4 = time.monotonic()
                        num_hit = frame.find_number(region=ocr_roi, min_confidence=0.70, format="dot")
                        ocr_num_ms = (time.monotonic() - t4) * 1000.0

                        uninstalled_err = None
                        try:
                            frame.find_text("開始", region=ocr_roi, alphabet="JAPANESE")
                        except macro.CapabilityError as exc:
                            uninstalled_err = str(exc)
                        assert uninstalled_err is not None, "expected uninstalled alphabet error"

                        text_val = text_hit.text if text_hit is not None else "MISS"
                        warm_val = warm_text_hit.text if warm_text_hit is not None else "MISS"
                        num_val = num_hit.value if num_hit is not None else None
                        cands = [c.text for c in read_res.candidates]
                        summary = (
                            f"parity run={run_num} batch_ms={batch_ms:.1f} color_ms={color_ms:.1f} "
                            f"color_score={color_hit.score:.2f} ocr_text={text_val} ocr_num_txt={warm_val} ocr_num={num_val} "
                            f"cands={cands} cold_text_ms={ocr_text_ms:.1f} warm_text_ms={warm_text_ms:.1f} read_ms={ocr_read_ms:.1f} num_ms={ocr_num_ms:.1f} "
                            f"uninstalled='{uninstalled_err}'"
                        )
                        helpers.log_step(macro, summary)
                        with (macro.log_dir / "qa_run.log").open("a", encoding="utf-8") as log_file:
                            log_file.write(summary + "\n")
                        probed = True

                    if target_hit is not None:
                        helpers.log_step(macro, f"project_match run={run_num} score={target_hit.score:.2f}")
                        target_hit.tap()
                macro.sleep(sleep_s)
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val manifestJson = """
            {"name":"QA Imported Zip Project","entryPoint":"bot/entry.py"}
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val settingsJson = """
            {
              "sleep_s": 0.45,
              "color_roi": [${colorRect.left}, ${colorRect.top}, ${colorRect.right}, ${colorRect.bottom}],
              "ocr_roi": [${ocrRect.left}, ${ocrRect.top}, ${ocrRect.right}, ${ocrRect.bottom}]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val zipFile = File(cacheDir, "qa_demo_project_import.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zip ->
            val entries = mapOf(
                "project.json" to manifestJson,
                "settings.json" to settingsJson,
                "helpers.py" to helperSource,
                "bot/entry.py" to entrySource,
                "templates/target.png" to pngBytes,
                "templates/missing.png" to missingBytes,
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
        const val QA_TEXT_SAMPLE = "Café 日本語 🎉"
    }
}
