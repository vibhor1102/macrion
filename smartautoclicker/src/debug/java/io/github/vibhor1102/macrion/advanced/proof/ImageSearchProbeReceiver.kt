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
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.ImageMatchMethod
import io.github.vibhor1102.macrion.core.detection.ImageMatchMask
import kotlin.math.abs
import kotlin.math.sqrt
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
                catch (error: RuntimeException) { flatRejected = error.message?.contains("CCOEFF requires image detail") == true }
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
            runMatchingMethodChecks(detector, ::record)
            runMaskChecks(detector, ::record)
            runAxisScaleChecks(detector, ::record)
            runThresholdChecks(detector, ::record)
            runRotationChecks(detector, ::record)
        } finally {
            frames.close(); detector.close(); pattern.recycle(); flat.recycle(); screen.recycle()
        }
    }

    /** Hand-stamped cardinal pixels verify direction, padding and independent mask geometry. */
    private fun runRotationChecks(detector: ImageDetector, record: (String, Boolean) -> Unit) {
        for (angle in listOf(0.0, 2 * Math.PI, -2 * Math.PI)) {
            record("rotation=$angle preserves exact zero/full-turn dimensions without screen pixels",
                detector.rotatedTemplateSize(10, 8, angle) == Point(10, 8))
        }
        record("diagonal preflight reports the padded integer canvas", detector.rotatedTemplateSize(10, 8, Math.PI / 4) == Point(15, 15))
        record("near-full turns remain distinct from exact turns", detector.rotatedTemplateSize(3, 3, 2 * Math.PI + 0.000001) != Point(3, 3))
        record("large finite radians remain bounded before degree conversion", detector.rotatedTemplateSize(3, 3, 1e308).let {
            it.x > 0 && it.y > 0 && it.x.toLong() * it.y <= 4L * 1024 * 1024
        })
        var budgetRejected = false
        try { detector.rotatedTemplateSize(4000, 1000, Math.PI / 4) }
        catch (error: RuntimeException) { budgetRejected = error.message?.contains("pixel budget") == true }
        record("rotation expansion respects the pixel budget before allocation", budgetRejected)
        val owned = mutableListOf<Bitmap>()
        fun image(width: Int, height: Int, color: Int) = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(color); owned.add(this) }
        fun picture(bitmap: Bitmap, block: () -> Unit) {
            detector.setScreenBitmap(bitmap, "synthetic:rotation")
            try { block() } finally { detector.releaseScreenBitmap(bitmap) }
        }
        try {
            fun color(x: Int, y: Int) = Color.rgb(40 + x * 60 + y * 11, 30 + x * 17 + y * 60, 50 + x * y * 31)
            val pattern = image(3, 3, Color.BLACK)
            val mask = image(3, 3, Color.WHITE)
            val transparent = image(5, 5, Color.TRANSPARENT)
            val opaque = image(5, 5, Color.rgb(10, 20, 30))
            val fixedMask = image(5, 5, Color.BLACK)
            val binary = image(5, 5, Color.BLACK)
            for (y in 0..2) for (x in 0..2) {
                val pixel = color(x, y)
                pattern.setPixel(x, y, pixel)
                // Independent expected 90-degree CCW pixel locations on a 5x5 canvas.
                transparent.setPixel(1 + y, 4 - x, pixel)
                opaque.setPixel(1 + y, 4 - x, pixel)
                fixedMask.setPixel(1 + y, 4 - x, Color.WHITE)
                binary.setPixel(1 + y, 4 - x, Color.rgb(if (Color.red(pixel) > 127) 255 else 0,
                    if (Color.green(pixel) > 127) 255 else 0, if (Color.blue(pixel) > 127) 255 else 0))
            }
            val angle = Math.PI / 2
            val canvas = detector.rotatedTemplateSize(3, 3, angle)
            record("cardinal rotation retains its enclosing padding", canvas == Point(5, 5))
            val area = Rect(0, 0, 5, 5)
            picture(transparent) {
                val hit = detector.findImages(pattern, 3, 3, area, 0.999, null, 1, rotation = angle).singleOrNull()
                record("rotated pixels agree with preflight and positive CCW direction", hit != null &&
                    hit.size == canvas && hit.position == Point(2, 2) && abs(hit.confidenceRate - 1.0) < 0.0001)
            }
            val rotatedMask = ImageMatchMask(mask, rotation = angle)
            picture(opaque) {
                record("rotated corners are not silently masked", detector.findImages(pattern, 3, 3, area,
                    0.999, null, 1, rotation = angle).isEmpty())
                record("an independently rotated mask excludes transparent corners", detector.findImages(pattern, 3, 3, area,
                    0.999, null, 1, mask = rotatedMask, rotation = angle).size == 1)
                record("a pre-shaped mask need not inherit parent sizing or rotation", detector.findImages(pattern, 3, 3, area,
                    0.999, null, 1, mask = ImageMatchMask(fixedMask, scaledWidth = 5, scaledHeight = 5), rotation = angle).size == 1)
                record("opposite rotation does not match the CCW fixture", detector.findImages(pattern, 3, 3, area,
                    0.999, null, 1, mask = ImageMatchMask(mask, rotation = -angle), rotation = -angle).isEmpty())
                var mismatchRejected = false
                try { detector.findImages(pattern, 3, 3, area, 0.7, null, 1, mask = ImageMatchMask(mask), rotation = angle) }
                catch (error: RuntimeException) { mismatchRejected = error.message?.contains("same dimensions") == true }
                record("plain masks never inherit rotation to hide dimension mismatches", mismatchRejected)
                record("rotation failures release template and mask pins", detector.findImages(pattern, 3, 3, area,
                    0.999, null, 1, mask = rotatedMask, rotation = angle).size == 1)
            }
            picture(binary) {
                record("rotation composes with template-only thresholding and a mask", detector.findImages(pattern, 3, 3, area,
                    0.999, null, 1, mask = rotatedMask, threshold = 127.0, rotation = angle).size == 1)
            }
            picture(pattern) {
                record("exact full turns preserve original pixels", detector.findImages(pattern, 3, 3, Rect(0, 0, 3, 3),
                    0.999, null, 1, rotation = 2 * Math.PI).size == 1)
            }
            val largeWhite = image(6, 6, Color.WHITE)
            val white = image(3, 3, Color.WHITE)
            fun unchanged() = (0..2).all { y -> (0..2).all { x -> pattern.getPixel(x, y) == color(x, y) } }
            picture(white) {
                // The previous condition borrowed pattern's 3x3 storage. Resize
                // a different asset to that same size through both shared paths.
                detector.detectImage(largeWhite, 3, 3, Rect(0, 0, 3, 3), 1)
                record("Smart resizing never overwrites a previously borrowed target", unchanged())
                detector.findImages(pattern, 3, 3, Rect(0, 0, 3, 3), 0.999, null, 1)
                detector.findImages(largeWhite, 3, 3, Rect(0, 0, 3, 3), 0.999, null, 1, ImageMatchMethod.SQDIFF)
                record("Advanced resizing never overwrites a previously borrowed target", unchanged())
            }
            record("rotation never mutates owned template pixels", (0..2).all { y -> (0..2).all { x -> pattern.getPixel(x, y) == color(x, y) } })
        } finally { owned.forEach { it.recycle() } }
    }

    /** Template-only cutoffs, preprocessing order and immutable owned pixels. */
    private fun runThresholdChecks(detector: ImageDetector, record: (String, Boolean) -> Unit) {
        val owned = mutableListOf<Bitmap>()
        fun image(width: Int, height: Int, color: Int = Color.BLACK) = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(color); owned.add(this) }
        fun picture(bitmap: Bitmap, block: () -> Unit) {
            detector.setScreenBitmap(bitmap, "synthetic:threshold")
            try { block() } finally { detector.releaseScreenBitmap(bitmap) }
        }
        try {
            val cutoff = image(2, 1).apply {
                setPixel(0, 0, Color.rgb(127, 127, 127)); setPixel(1, 0, Color.rgb(128, 128, 128))
            }
            val binary = image(2, 1).apply { setPixel(1, 0, Color.WHITE) }
            picture(binary) {
                for (value in listOf(127.0, 127.9)) record("threshold=$value preserves fractional cutoff without rounding up",
                    detector.findImages(cutoff, 2, 1, Rect(0, 0, 2, 1), 0.999, null, 1,
                        ImageMatchMethod.SQDIFF, false, threshold = value).size == 1)
                record("values equal to the cutoff become zero", detector.findImages(cutoff, 2, 1,
                    Rect(0, 0, 2, 1), 0.999, null, 1, ImageMatchMethod.SQDIFF, false, threshold = 128.0).isEmpty())
            }
            val color = image(1, 1, Color.rgb(100, 200, 80))
            val green = image(1, 1, Color.GREEN)
            picture(green) {
                record("color threshold acts per channel without implicitly enabling grayscale", detector.findImages(color, 1, 1,
                    Rect(0, 0, 1, 1), 0.999, null, 1, ImageMatchMethod.SQDIFF, false, threshold = 127.0).size == 1)
            }
            val raw = image(1, 1, Color.rgb(30, 230, 40))
            picture(raw) {
                val normalization = sqrt(130050.0 * 120425.0)
                val base = 1.0 - 3125.0 / normalization
                val hit = detector.findImages(color, 1, 1, Rect(0, 0, 1, 1), 0.1, null, 1,
                    ImageMatchMethod.SQDIFF, false, threshold = 127.9).single()
                record("threshold leaves screenshot channels unchanged", abs(hit.confidenceRate - base * base * base) < 0.0001)
            }
            picture(color) {
                record("extra HSV verification still compares original template colors", detector.findImages(color, 1, 1,
                    Rect(0, 0, 1, 1), 0.1, 0.0, 1, ImageMatchMethod.CCORR, false, threshold = 127.0).size == 1)
                record("later searches retain original pixels after thresholding", detector.findImages(color, 1, 1,
                    Rect(0, 0, 1, 1), 0.999, null, 1, ImageMatchMethod.SQDIFF, false).size == 1)
            }
            record("thresholding never mutates owned template bitmaps", color.getPixel(0, 0) == Color.rgb(100, 200, 80))
            val averaged = image(2, 2).apply {
                setPixel(1, 0, Color.rgb(200, 200, 200)); setPixel(1, 1, Color.rgb(200, 200, 200))
            }
            val black = image(1, 1)
            picture(black) {
                record("resizing precedes binary thresholding", detector.findImages(averaged, 1, 1,
                    Rect(0, 0, 1, 1), 0.999, null, 1, ImageMatchMethod.SQDIFF, false, threshold = 100.0).size == 1)
                val whiteMask = image(1, 1, Color.WHITE)
                record("cutoff 255 thresholds alpha as well as RGB", detector.findImages(color, 1, 1,
                    Rect(0, 0, 1, 1), 0.1, null, 1, ImageMatchMethod.CCORR, false, ImageMatchMask(whiteMask), 255.0).isEmpty())
            }
            val colors = image(2, 1, Color.RED).apply { setPixel(1, 0, Color.GREEN) }
            picture(binary) {
                record("grayscale conversion precedes the cutoff", detector.findImages(colors, 2, 1,
                    Rect(0, 0, 2, 1), 0.999, null, 1, ImageMatchMethod.SQDIFF, true, threshold = 100.0).size == 1)
                var flatRejected = false
                try { detector.findImages(colors, 2, 1, Rect(0, 0, 2, 1), 0.7, null, 1, threshold = 255.0) }
                catch (error: RuntimeException) { flatRejected = error.message?.contains("CCOEFF requires image detail") == true }
                record("CCOEFF checks variation after thresholding", flatRejected)
            }
            val dark = image(2, 1, Color.rgb(1, 1, 1)).apply { setPixel(1, 0, Color.rgb(2, 2, 2)) }
            picture(dark) {
                record("exactly zero disables thresholding", detector.findImages(dark, 2, 1,
                    Rect(0, 0, 2, 1), 0.999, null, 1, ImageMatchMethod.SQDIFF, false, threshold = 0.0).size == 1)
                record("positive fractions below one still activate thresholding", detector.findImages(dark, 2, 1,
                    Rect(0, 0, 2, 1), 0.999, null, 1, ImageMatchMethod.SQDIFF, false, threshold = 0.5).isEmpty())
            }
            val faintMask = image(1, 1, Color.rgb(0, 0, 1))
            picture(color) {
                record("mask threshold is independent of parent preprocessing", detector.findImages(color, 1, 1,
                    Rect(0, 0, 1, 1), 0.999, null, 1, ImageMatchMethod.SQDIFF, false,
                    ImageMatchMask(faintMask, threshold = 0.5)).size == 1)
                for (mask in listOf(ImageMatchMask(faintMask, threshold = 1.0),
                        ImageMatchMask(faintMask, grayscale = true, threshold = 0.5))) {
                    var emptyRejected = false
                    try { detector.findImages(color, 1, 1, Rect(0, 0, 1, 1), 0.7, null, 1,
                        ImageMatchMethod.SQDIFF, false, mask) }
                    catch (error: RuntimeException) { emptyRejected = error.message?.contains("excludes every pixel") == true }
                    record("mask grayscale=${mask.grayscale} cutoff=${mask.threshold} fully excludes black including alpha", emptyRejected)
                }
                record("threshold failures release mask pins and preserve its pixels", faintMask.getPixel(0, 0) == Color.rgb(0, 0, 1) &&
                    detector.findImages(color, 1, 1, Rect(0, 0, 1, 1), 0.999, null, 1,
                        ImageMatchMethod.SQDIFF, false, ImageMatchMask(faintMask)).size == 1)
            }
        } finally { owned.forEach { it.recycle() } }
    }

    /** Axis replacement and portable sizing must reach the existing native resizer unchanged. */
    private fun runAxisScaleChecks(detector: ImageDetector, record: (String, Boolean) -> Unit) {
        val pattern = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888)
        val mask = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val screen = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        try {
            for (y in 0..1) for (x in 0..2) {
                val value = 40 + x * 50 + y * 30
                pattern.setPixel(x, y, Color.rgb(value, value, value))
            }
            // Independent expected pixels: 2x device scaling, x3/y2 template scaling.
            for (y in 0 until 8) for (x in 0 until 18) screen.setPixel(7 + x, 9 + y, pattern.getPixel(x / 6, y / 4))
            val geometry = AdvancedImageGeometry(80, 60, AdvancedScreenRect(0, 0, 3, 2), AdvancedScreenRect(0, 0, 80, 60))
            val request = JSONObject().put("target", "synthetic").put("scale", 2.0).put("scale_x", 3.0)
                .put("similarity", 0.999).put("color_tolerance", JSONObject.NULL).put("limit", 1)
                .put("region", JSONObject().put("left", 7).put("top", 9).put("right", 25).put("bottom", 17))
            val options = resolveScreenImageSearch(request, geometry, 3, 2, 160, 120)
            record("axis overrides replace uniform scaling before display scaling", options.width == 18 && options.height == 8)
            detector.setScreenBitmap(screen, "synthetic:axis-scales")
            try {
                for (masked in listOf(false, true)) {
                    val hit = detector.findImages(pattern, options.width, options.height, options.region,
                        0.999, null, 1, ImageMatchMethod.CCOEFF, false, if (masked) ImageMatchMask(mask) else null).singleOrNull()
                    record("axis-scaled native pixels and mask=$masked match their portable dimensions", hit != null &&
                        hit.position == Point(16, 13) && hit.size == Point(18, 8) && abs(hit.confidenceRate - 1.0) < 0.0001)
                }
            } finally { detector.releaseScreenBitmap(screen) }
        } finally { pattern.recycle(); mask.recycle(); screen.recycle() }
    }

    /** Independent synthetic fixtures for the native method, channel and score contracts. */
    private fun runMatchingMethodChecks(detector: ImageDetector, record: (String, Boolean) -> Unit) {
        val pattern = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(100, 100, 100)) }
        val sample = Bitmap.createBitmap(3, 1, Bitmap.Config.ARGB_8888).apply {
            setPixel(0, 0, Color.rgb(100, 100, 100))
            setPixel(1, 0, Color.rgb(120, 120, 120))
            setPixel(2, 0, Color.rgb(180, 180, 180))
        }
        try {
            detector.setScreenBitmap(sample, "synthetic:matching-methods")
            try {
                val templateEnergy = 3.0 * 100 * 100 + 255.0 * 255
                val observedEnergy = 3.0 * 120 * 120 + 255.0 * 255
                val normalization = sqrt(templateEnergy * observedEnergy)
                val expectedCorr = (3.0 * 100 * 120 + 255.0 * 255) / normalization
                val base = 1.0 - 3.0 * 20 * 20 / normalization
                val expectedDiff = base * base * base
                for ((method, expected) in listOf(ImageMatchMethod.CCORR to expectedCorr, ImageMatchMethod.SQDIFF to expectedDiff)) {
                    val hit = detector.findImages(pattern, 1, 1, Rect(1, 0, 2, 1), 0.1, null, 1, method, false).single()
                    record("${method.key} normalized color score", abs(hit.confidenceRate - expected) < 0.00002)
                    record("${method.key} rejects above score cutoff", detector.findImages(pattern, 1, 1,
                        Rect(1, 0, 2, 1), expected + 0.0001, null, 1, method, false).isEmpty())
                    val hits = detector.findImages(pattern, 1, 1, Rect(0, 0, 3, 1), 0.1, null, 3, method, false)
                    record("${method.key} ranks stronger occurrences first", hits.size == 3 &&
                        hits.map { it.position.x } == listOf(0, 1, 2) &&
                        hits.zipWithNext().all { (a, b) -> a.confidenceRate >= b.confidenceRate })
                }
            } finally { detector.releaseScreenBitmap(sample) }
            pattern.eraseColor(Color.BLACK)
            sample.eraseColor(Color.BLACK)
            detector.setScreenBitmap(sample, "synthetic:opaque-black")
            try {
                for (method in listOf(ImageMatchMethod.CCORR, ImageMatchMethod.SQDIFF)) {
                    val hits = detector.findImages(pattern, 1, 1, Rect(0, 0, 3, 1), 0.99, null, 3, method, false)
                    record("${method.key} accepts identical opaque black pixels", hits.size == 3 &&
                        hits.all { abs(it.confidenceRate - 1.0) < 0.00002 })
                }
            } finally { detector.releaseScreenBitmap(sample) }
        } finally { pattern.recycle(); sample.recycle() }

        val colors = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val swapped = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val darkRed = Color.rgb(255, 0, 0)
        val darkGreen = Color.rgb(0, 130, 0)
        for (y in 0..1) for (x in 0..1) {
            val first = (x + y) % 2 == 0
            colors.setPixel(x, y, if (first) darkRed else darkGreen)
            swapped.setPixel(x, y, if (first) darkGreen else darkRed)
        }
        try {
            detector.setScreenBitmap(swapped, "synthetic:equal-luminance-colors")
            try {
                record("default color channels distinguish equal-luminance colors", detector.findImages(colors, 2, 2,
                    Rect(0, 0, 2, 2), 0.99, null, 1, ImageMatchMethod.CCORR, false).isEmpty())
                record("explicit grayscale ignores those color differences", detector.findImages(colors, 2, 2,
                    Rect(0, 0, 2, 2), 0.99, null, 1, ImageMatchMethod.CCORR, true).size == 1)
            } finally { detector.releaseScreenBitmap(swapped) }
            detector.setScreenBitmap(colors, "synthetic:color-only-template-detail")
            try {
                record("default CCOEFF accepts color detail lost by grayscale", detector.findImages(colors, 2, 2,
                    Rect(0, 0, 2, 2), 0.99, null, 1).size == 1)
                var rejected = false
                try { detector.findImages(colors, 2, 2, Rect(0, 0, 2, 2), 0.99, null, 1, ImageMatchMethod.CCOEFF, true) }
                catch (error: RuntimeException) { rejected = error.message?.contains("CCOEFF requires image detail") == true }
                record("grayscale CCOEFF retains flat-template protection", rejected)
            } finally { detector.releaseScreenBitmap(colors) }
        } finally { colors.recycle(); swapped.recycle() }

        val flat = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        val adjacent = Bitmap.createBitmap(4, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GRAY) }
        try {
            detector.setScreenBitmap(adjacent, "synthetic:touching-occurrences")
            try {
                for (method in listOf(ImageMatchMethod.CCORR, ImageMatchMethod.SQDIFF)) {
                    val hits = detector.findImages(flat, 2, 2, Rect(0, 0, 4, 2), 0.99, null, 4, method, false)
                    record("${method.key} removes overlaps but keeps touching occurrences", hits.size == 2 &&
                        hits.map { it.position.x }.toSet() == setOf(1, 3))
                }
            } finally { detector.releaseScreenBitmap(adjacent) }
        } finally { flat.recycle(); adjacent.recycle() }
    }

    /** Generated masks never touch user captures; every native pin drains before recycling. */
    private fun runMaskChecks(detector: ImageDetector, record: (String, Boolean) -> Unit) {
        val owned = mutableListOf<Bitmap>()
        fun image(width: Int, height: Int, color: Int) = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(color); owned.add(this) }
        fun picture(bitmap: Bitmap, block: () -> Unit) {
            detector.setScreenBitmap(bitmap, "synthetic:mask")
            try { block() } finally { detector.releaseScreenBitmap(bitmap) }
        }
        try {
            val pattern = image(4, 2, Color.RED)
            val screen = image(4, 2, Color.BLUE)
            val mask = image(4, 2, Color.BLACK)
            for (y in 0..1) for (x in 0..1) {
                val value = 40 + x * 80 + y * 30
                pattern.setPixel(x, y, Color.rgb(value, value, value))
                screen.setPixel(x, y, pattern.getPixel(x, y))
                mask.setPixel(x, y, Color.WHITE)
            }
            picture(screen) {
                for (method in ImageMatchMethod.entries) for (grayscale in listOf(false, true)) {
                    val hits = detector.findImages(pattern, 4, 2, Rect(0, 0, 4, 2), 0.999, 0.01, 1,
                        method, grayscale, ImageMatchMask(mask))
                    record("${method.key} grayscale=$grayscale ignores masked pixels in similarity and color verification",
                        hits.size == 1 && abs(hits.single().confidenceRate - 1.0) < 0.0001)
                }
                mask.eraseColor(Color.BLACK)
                var emptyRejected = false
                try { detector.findImages(pattern, 4, 2, Rect(0, 0, 4, 2), 0.7, null, 1,
                    ImageMatchMethod.SQDIFF, false, ImageMatchMask(mask)) }
                catch (error: RuntimeException) { emptyRejected = error.message?.contains("excludes every pixel") == true }
                record("opaque black mask excludes alpha and is rejected when empty", emptyRejected)
                mask.setPixel(0, 0, Color.WHITE)
                var flatRejected = false
                try { detector.findImages(pattern, 4, 2, Rect(0, 0, 4, 2), 0.7, null, 1,
                    ImageMatchMethod.CCOEFF, false, ImageMatchMask(mask)) }
                catch (error: RuntimeException) { flatRejected = error.message?.contains("CCOEFF requires image detail") == true }
                record("CCOEFF variation guard considers only selected pixels", flatRejected)
                record("mask locks recover after rejected masks", detector.findImages(pattern, 4, 2,
                    Rect(0, 0, 4, 2), 0.99, null, 1, ImageMatchMethod.SQDIFF, false, ImageMatchMask(mask)).size == 1)
            }
            picture(pattern) {
                record("one asset can be both image and mask without double-unpin", detector.findImages(pattern, 4, 2,
                    Rect(0, 0, 4, 2), 0.99, null, 1, ImageMatchMethod.CCOEFF, false, ImageMatchMask(pattern)).size == 1)
            }
            for (y in 0..1) for (x in 0..1) mask.setPixel(x, y, Color.WHITE)
            val candidates = image(8, 2, Color.rgb(120, 120, 120))
            for (y in 0..1) for (x in 0..3) candidates.setPixel(x + 4, y, pattern.getPixel(x, y))
            picture(candidates) {
                val hits = detector.findImages(pattern, 4, 2, Rect(0, 0, 8, 2), 0.999, null, 4,
                    ImageMatchMethod.CCOEFF, false, ImageMatchMask(mask))
                record("undefined masked candidates do not hide a valid occurrence", hits.size == 1 && hits.single().position.x == 6)
            }

            val flat = image(4, 1, Color.RED)
            val changed = image(4, 1, Color.BLUE)
            flat.setPixel(0, 0, Color.rgb(100, 100, 100))
            changed.setPixel(0, 0, Color.rgb(120, 120, 120))
            val onePixel = image(4, 1, Color.BLACK).apply { setPixel(0, 0, Color.WHITE) }
            picture(changed) {
                val normalization = sqrt((3.0 * 100 * 100 + 255.0 * 255) * (3.0 * 120 * 120 + 255.0 * 255))
                val corr = (3.0 * 100 * 120 + 255.0 * 255) / normalization
                val base = 1.0 - 3.0 * 20 * 20 / normalization
                for ((method, expected) in listOf(ImageMatchMethod.CCORR to corr, ImageMatchMethod.SQDIFF to base * base * base)) {
                    val hit = detector.findImages(flat, 4, 1, Rect(0, 0, 4, 1), 0.1, null, 1,
                        method, false, ImageMatchMask(onePixel)).single()
                    record("${method.key} black mask alpha does not dilute normalization", abs(hit.confidenceRate - expected) < 0.0001)
                }
                onePixel.setPixel(0, 0, Color.rgb(0, 0, 1))
                val nonzero = detector.findImages(flat, 4, 1, Rect(0, 0, 4, 1), 0.1, null, 1,
                    ImageMatchMethod.CCORR, false, ImageMatchMask(onePixel)).single()
                record("nonzero mask values select pixels without soft weighting", abs(nonzero.confidenceRate - corr) < 0.0001)
                var grayEmpty = false
                try { detector.findImages(flat, 4, 1, Rect(0, 0, 4, 1), 0.1, null, 1,
                    ImageMatchMethod.CCORR, false, ImageMatchMask(onePixel, grayscale = true)) }
                catch (error: RuntimeException) { grayEmpty = error.message?.contains("excludes every pixel") == true }
                record("mask preprocessing uses its own grayscale setting", grayEmpty)
            }
        } finally { owned.forEach { it.recycle() } }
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
