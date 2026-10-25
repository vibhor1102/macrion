/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Point
import android.util.Log
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.OCRModelsRepository
import io.github.vibhor1102.macrion.advanced.overlay.ADVANCED_OCR_PROBE_TAG
import io.github.vibhor1102.macrion.advanced.overlay.runAdvancedOcrProbe
import java.io.File
import kotlinx.coroutines.runBlocking
import io.github.vibhor1102.macrion.core.detection.NativeDetector
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** Shell-only generated bitmap checks. Does not capture the screen or dispatch input. */
class ImageSearchProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.getStringExtra("run")?.takeIf { it.matches(Regex("[a-f0-9]{32}")) } ?: return
        if (!running.compareAndSet(false, true)) return
        val app = context.applicationContext
        val ocr = intent.getBooleanExtra("ocr", false)
        val pending = goAsync()
        Thread({
            val checks = JSONArray()
            val report = JSONObject().put("scope", "generated bitmaps only; no capture or input").put("checks", checks)
            try {
                if (ocr) {
                    val repository = EntryPointAccessors.fromApplication(app, OcrProbeEntryPoint::class.java).ocrModelsRepository()
                    val metrics = app.resources.displayMetrics
                    val directory = File(checkNotNull(app.getExternalFilesDir(null)), "ocr-probe/${System.currentTimeMillis()}")
                    val passed = runBlocking { runAdvancedOcrProbe(repository, Point(metrics.widthPixels, metrics.heightPixels), directory) }
                    checks.put(JSONObject().put("name", "native raw OCR and legacy matching").put("passed", passed))
                } else runChecks(checks)
                report.put("passed", (0 until checks.length()).all { checks.getJSONObject(it).getBoolean("passed") })
            } catch (error: Exception) {
                report.put("passed", false).put("error", Log.getStackTraceString(error).take(12000))
                if (ocr) Log.e(ADVANCED_OCR_PROBE_TAG, "SUMMARY FAIL run=$token error=${error.message}", error)
            } finally {
                val encoded = report.toString()
                val chunks = encoded.chunked(2500)
                chunks.forEachIndexed { index, chunk -> Log.i(TAG, "REPORT $token $index/${chunks.size} $chunk") }
                Log.i(TAG, "SUMMARY $token ${report.getBoolean("passed")}")
                running.set(false)
                pending.finish()
            }
        }, "Macrion-image-checks").start()
    }

    private fun runChecks(checks: JSONArray) {
        fun record(name: String, passed: Boolean) { checks.put(JSONObject().put("name", name).put("passed", passed)) }
        val detector = checkNotNull(NativeDetector.newInstance()) { "Native detector unavailable" }
        val pattern = Bitmap.createBitmap(10, 8, Bitmap.Config.ARGB_8888)
        val flat = Bitmap.createBitmap(5, 5, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val screen = Bitmap.createBitmap(96, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(12, 12, 12)) }
        val frames = RetainedScreenFrames()
        for (y in 0 until pattern.height) for (x in 0 until pattern.width) {
            val value = 40 + ((x * 71 + y * 37 + x * y * 11) % 140)
            pattern.setPixel(x, y, Color.rgb(value, value, value))
        }
        fun stamp(x: Int, y: Int, shift: Int = 0) {
            for (py in 0 until pattern.height) for (px in 0 until pattern.width) {
                val value = Color.red(pattern.getPixel(px, py)) + shift
                screen.setPixel(x + px, y + py, Color.rgb(value, value, value))
            }
        }
        fun search(area: Rect = Rect(0, 0, 96, 64), color: Double? = null, limit: Int = 256,
                   width: Int = 10, height: Int = 8) = detector.findImages(pattern, width, height, area, 0.99, color, limit)
        detector.init()
        try {
            stamp(5, 7); stamp(45, 31); stamp(72, 8, shift = 50)
            val retained = checkNotNull(screen.copy(Bitmap.Config.ARGB_8888, false))
            try {
                frames.adopt("1".repeat(32), retained)
            } catch (error: Throwable) {
                retained.recycle()
                throw error
            }
            detector.setScreenBitmap(retained, "synthetic:image-search")
            try {
                val hits = search()
                record("multiple independent occurrences", hits.size == 3)
                record("normalized match scores", hits.all { it.confidenceRate in 0.99..1.0 })
                record("bounds and centers in full frame", hits.map { it.position.x to it.position.y }.toSet() ==
                    setOf(10 to 11, 50 to 35, 77 to 12) && hits.all { it.size.x == 10 && it.size.y == 8 })
                val verified = search(color = 1.0)
                record("separate color verification rejects brightness decoy", verified.size == 2 &&
                    verified.map { it.position.x }.toSet() == setOf(10, 50))
                record("single best-match limit", search(limit = 1).size == 1)
                record("cropped searches keep global coordinates", search(Rect(40, 25, 65, 48)).single().position.x == 50)
                record("ordinary absence", search(Rect(0, 50, 20, 64)).isEmpty())
                var flatRejected = false
                try { detector.findImages(flat, 5, 5, Rect(0, 0, 96, 64), 0.7, null, 1) }
                catch (error: RuntimeException) { flatRejected = error.message?.contains("no grayscale detail") == true }
                record("flat templates cannot match the whole screen", flatRejected)
                record("engine recovers after rejected template", search(color = 1.0).size == 2)
                screen.eraseColor(Color.BLACK)
                record("retained capture survives source mutation", search().size == 3)
                val legacy = detector.detectImage(pattern, 10, 8, Rect(0, 0, 96, 64), 20)
                record("Smart matcher remains callable", legacy.isDetected)
            } finally { detector.releaseScreenBitmap(retained) }
            detector.setScreenBitmap(screen, "synthetic:new-frame")
            try { record("a new capture sees changed content", search().isEmpty()) }
            finally { detector.releaseScreenBitmap(screen) }
            val scaled = Bitmap.createScaledBitmap(pattern, 20, 16, false)
            try {
                for (y in 0 until scaled.height) for (x in 0 until scaled.width) screen.setPixel(x + 22, y + 21, scaled.getPixel(x, y))
                detector.setScreenBitmap(screen, "synthetic:scaled")
                try {
                    val hit = search(width = 20, height = 16).single()
                    record("scaled template dimensions and center", hit.size.x == 20 && hit.size.y == 16 &&
                        hit.position.x == 32 && hit.position.y == 29)
                    val geometry = AdvancedImageGeometry(48, 24, AdvancedScreenRect(0, 0, 10, 8), AdvancedScreenRect(10, 5, 30, 20))
                    fun mapped(anchor: String): ScreenImageSearchOptions {
                        val layout = JSONObject().put("deviceWidth", 96).put("deviceHeight", 64)
                            .put("policy", "fit").put("anchor", anchor).put("viewport", JSONObject()
                                .put("left", 0).put("top", 0).put("right", 96).put("bottom", 64))
                        val request = JSONObject().put("target", "synthetic").put("similarity", 0.99).put("scale", 1.0)
                            .put("color_tolerance", JSONObject.NULL).put("limit", 1).put("layout", layout)
                        return resolveScreenImageSearch(request, geometry, 10, 8, 96, 64)
                    }
                    val centered = mapped("center")
                    val centeredHits = detector.findImages(pattern, centered.width, centered.height, centered.region, 0.99, null, 1)
                    record("fit layout aligns template scaling and saved search region", centeredHits.singleOrNull()?.position?.let {
                        it.x == 32 && it.y == 29
                    } == true)
                    val bottom = mapped("bottom")
                    record("anchored search region keeps actual global coordinates", detector.findImages(pattern, bottom.width,
                        bottom.height, bottom.region, 0.99, null, 1).isEmpty())
                } finally { detector.releaseScreenBitmap(screen) }
            } finally { scaled.recycle() }
        } finally {
            frames.close(); detector.close(); pattern.recycle(); flat.recycle(); screen.recycle()
        }
    }

    private companion object {
        const val TAG = "MacrionImageProbe"
        val running = AtomicBoolean()
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface OcrProbeEntryPoint {
    fun ocrModelsRepository(): OCRModelsRepository
}
