/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.os.Process
import android.system.Os
import android.util.Log
import io.github.vibhor1102.macrion.advanced.proof.prepareScreenProofOcrModels
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.OCRModelsRepository
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRAlphabet
import io.github.vibhor1102.macrion.core.detection.NativeDetector
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal const val ADVANCED_OCR_PROBE_TAG = "AdvancedOcrProbe"
private const val PROBE_DIRECTORY_ENV = "MACRION_OCR_PROBE_DIR"
private const val PROBE_THREAD_ENV = "MACRION_OCR_PROBE_TID"

/** Opt-in diagnostic: generated local fixture pixels only, without projection or input gestures. */
internal suspend fun runAdvancedOcrProbe(
    repository: OCRModelsRepository,
    dimensions: Point,
    outputDirectory: File,
): Boolean {
    val models = prepareScreenProofOcrModels(repository, setOf(OCRAlphabet.LATIN))
    currentCoroutineContext().ensureActive()
    return withContext(Dispatchers.Default) {
        // No suspension occurs after initialization: ImageDetector requires one native thread.
        val context = currentCoroutineContext()
        context.ensureActive()
        val detector = checkNotNull(NativeDetector.newInstance()) { "The native OCR engine is unavailable." }
        var passed = 0
        var checks = 0
        try {
            check(outputDirectory.isDirectory || outputDirectory.mkdirs()) { "Unable to create OCR probe output directory." }
            val renderer = TextScreenProofPanelRenderer(dimensions)
            val panel = renderer.panel
            val region = Rect(panel.left, panel.top, panel.right, panel.bottom)
            Log.i(ADVANCED_OCR_PROBE_TAG, "BEGIN geometry=${dimensions.x}x${dimensions.y} panel=$region " +
                "font=sans-serif/normal defaultTextSize=${renderer.defaultTextSize} output=${outputDirectory.absolutePath}")
            detector.init()
            context.ensureActive()
            check(detector.loadTextDetectionModels(models.detectionPath, models.recognitionPaths)) {
                "The native OCR probe could not load the installed Latin models."
            }
            val variants = listOf(
                "actual-normal" to renderer.defaultTextSize,
                "font-48" to 48f,
                "font-72" to 72f,
                "font-120" to 120f,
            )
            for ((variant, fontSize) in variants) {
                for ((state, label) in listOf("ready" to TEXT_SCREEN_PROOF_READY_TEXT, "done" to TEXT_SCREEN_PROOF_DONE_TEXT)) {
                    context.ensureActive()
                    val bitmap = Bitmap.createBitmap(dimensions.x, dimensions.y, Bitmap.Config.ARGB_8888)
                    try {
                        val canvas = Canvas(bitmap)
                        canvas.drawColor(Color.rgb(17, 34, 51))
                        val fittedTextSize = renderer.draw(canvas, label, fontSize)
                        try {
                            detector.setScreenBitmap(bitmap, "AdvancedOcrProbe/$variant/$state")
                            val raw = detector.readText(OCRAlphabet.LATIN.name, region)
                            // The detector exposes independent blocks, not reading order.
                            // These generated fixtures contain one left-to-right line.
                            val rawText = raw.sortedBy { it.bounds.left }.joinToString(" ") { it.text }
                            val rawSuccess = raw.isNotEmpty() && raw.all { region.contains(it.bounds) &&
                                it.confidence.isFinite() && it.confidence in 0.0..1.0 } &&
                                rawText.replace(" ", "").contains(label.replace(" ", ""))
                            checks++
                            if (rawSuccess) passed++
                            Log.i(ADVANCED_OCR_PROBE_TAG, "CHECK ${if (rawSuccess) "PASS" else "FAIL"} " +
                                "variant=$variant state=$state case=raw-text text='$rawText' blocks=${raw.size}")
                            for ((expectPresent, expected) in listOf(true to label,
                                false to if (state == "ready") TEXT_SCREEN_PROOF_DONE_TEXT else TEXT_SCREEN_PROOF_READY_TEXT)) {
                                context.ensureActive()
                                val case = if (expectPresent) "positive" else "negative"
                                val directory = File(outputDirectory, "$variant-$state-$case")
                                check(directory.isDirectory || directory.mkdirs()) { "Unable to create OCR probe case directory." }
                                val result = withProbeEnvironment(directory) {
                                    detector.detectText(expected, OCRAlphabet.LATIN.name, region, 90)
                                }
                                context.ensureActive()
                                val validPosition = region.contains(result.position.x, result.position.y)
                                val success = if (expectPresent) result.isDetected && result.confidenceRate.isFinite() &&
                                    result.confidenceRate >= 90.0 && validPosition else !result.isDetected
                                checks++
                                if (success) passed++
                                val halfWidth = result.size.x / 2
                                val halfHeight = result.size.y / 2
                                val bounds = Rect(result.position.x - halfWidth, result.position.y - halfHeight,
                                    result.position.x - halfWidth + result.size.x, result.position.y - halfHeight + result.size.y)
                                val message = "CHECK ${if (success) "PASS" else "FAIL"} variant=$variant state=$state " +
                                    "case=$case rendered='$label' expected='$expected' fontSize=$fittedTextSize " +
                                    "detected=${result.isDetected} score=${result.confidenceRate} " +
                                    "center=${result.position.x},${result.position.y} bounds=$bounds output=${directory.absolutePath}"
                                if (success) Log.i(ADVANCED_OCR_PROBE_TAG, message) else Log.w(ADVANCED_OCR_PROBE_TAG, message)
                            }
                        } finally {
                            detector.releaseScreenBitmap(bitmap)
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
            Log.i(ADVANCED_OCR_PROBE_TAG, "SUMMARY ${if (checks == passed) "PASS" else "FAIL"} " +
                "checks=$checks passed=$passed failed=${checks - passed} output=${outputDirectory.absolutePath}")
            checks == passed
        } finally {
            detector.close()
        }
    }
}

/** Native debug saves are gated by both this temporary directory and the calling thread ID. */
private inline fun <T> withProbeEnvironment(directory: File, block: () -> T): T {
    val previousDirectory = Os.getenv(PROBE_DIRECTORY_ENV)
    val previousThread = Os.getenv(PROBE_THREAD_ENV)
    try {
        Os.setenv(PROBE_DIRECTORY_ENV, directory.absolutePath, true)
        Os.setenv(PROBE_THREAD_ENV, Process.myTid().toString(), true)
        return block()
    } finally {
        if (previousDirectory == null) Os.unsetenv(PROBE_DIRECTORY_ENV) else Os.setenv(PROBE_DIRECTORY_ENV, previousDirectory, true)
        if (previousThread == null) Os.unsetenv(PROBE_THREAD_ENV) else Os.setenv(PROBE_THREAD_ENV, previousThread, true)
    }
}
