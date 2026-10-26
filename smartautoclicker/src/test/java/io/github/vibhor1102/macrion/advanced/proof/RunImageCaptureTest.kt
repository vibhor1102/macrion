/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedReferenceLayout
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.ImageMatchMask
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Real host ownership/routing with a controlled matcher oracle; no claim of native accuracy. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RunImageCaptureTest {
    private val frameId = "1".repeat(32)
    private fun capture(name: String = "portrait", crop: Rect? = Rect(1, 1, 3, 3)) = JSONObject().put("target", name).also {
        crop?.let { bounds -> it.put("region", JSONObject().put("left", bounds.left).put("top", bounds.top)
            .put("right", bounds.right).put("bottom", bounds.bottom)) }
    }
    private fun search(name: String) = JSONObject().put("target", name).put("similarity", .7).put("scale", 1.0)
        .put("color_tolerance", JSONObject.NULL).put("limit", 1)
    private fun size(name: String) = JSONObject().put("target", name).put("scale", 1.0)

    @Test fun `catalog observes current committed names without acquiring or changing pixels`() = runTest {
        val f = fixture()
        try {
            val empty = f.execute("template_catalog", JSONObject())
            assertEquals(0L, empty.getLong("captureGeneration"))
            assertEquals(0, empty.getJSONArray("capturedNames").length())
            assertEquals(0, f.captures)
            f.execute("capture_template", capture())
            val count = f.captures
            val named = f.execute("template_catalog", JSONObject())
            assertEquals(1L, named.getLong("captureGeneration"))
            assertEquals(listOf("portrait"), (0 until named.getJSONArray("capturedNames").length())
                .map { named.getJSONArray("capturedNames").getString(it) })
            f.execute("find_images", search("portrait"))
            val pixels = f.templates.last()
            f.execute("template_catalog", JSONObject())
            assertFalse(pixels.isRecycled)
            f.execute("clear_template", JSONObject().put("target", "portrait"))
            val cleared = f.execute("template_catalog", JSONObject())
            assertEquals(2L, cleared.getLong("captureGeneration"))
            assertEquals(0, cleared.getJSONArray("capturedNames").length())
            assertEquals(count + 1, f.captures) // Only the explicit search acquired another picture.
            expectFailure<IllegalArgumentException> {
                f.execute("template_catalog", JSONObject().put("target", "portrait"))
            }
        } finally { f.close() }
    }

    @Test fun `live captures replace names across search inspection and image checks without changing saved assets`() = runTest {
        val f = fixture()
        try {
            f.execute("find_images", search("button"))
            val saved = f.templates.last()
            assertEquals(Color.GREEN, saved.getPixel(0, 0))
            assertEquals(2, f.sizes.last().x) // Saved 3x2 reference maps to a 6x4 display.
            val captured = f.execute("capture_template", capture("button"))
            assertEquals(2, captured.getInt("width"))
            assertEquals(6, captured.getInt("frameWidth"))
            assertEquals(2, f.execute("template_size", size("button")).getInt("width"))
            f.execute("find_images", search("button"))
            val first = f.templates.last()
            assertEquals(Color.RED, first.getPixel(0, 0))
            assertEquals(Point(2, 2), f.sizes.last()) // Captured pixels are never scaled twice.
            assertFalse(saved.isRecycled)
            f.source.eraseColor(Color.BLUE)
            f.execute("capture_template", capture("button", Rect(0, 0, 3, 2)))
            assertTrue(first.isRecycled)
            f.execute("detect_image", JSONObject().put("target", "button"))
            assertEquals(Color.BLUE, f.templates.last().getPixel(0, 0))
            assertEquals(Point(3, 2), f.sizes.last())
            val original = checkNotNull(BitmapFactory.decodeByteArray(f.savedBytes, 0, f.savedBytes.size))
            try { assertEquals(Color.GREEN, original.getPixel(0, 0)) } finally { original.recycle() }
            assertTrue(f.copies.all { it.isRecycled })
            f.capabilities.close()
            assertTrue(f.templates.all { it.isRecycled })
            assertFalse(f.source.isRecycled)
        } finally { f.close() }
    }

    @Test fun `fixed-frame full and partial crops survive frame closure without reacquiring`() = runTest {
        val f = fixture()
        try {
            f.source.setPixel(2, 1, Color.YELLOW)
            f.execute("capture_frame", JSONObject().put("frame", frameId))
            f.source.eraseColor(Color.BLUE)
            f.execute("capture_template", capture("whole", null).put("frame", frameId))
            f.execute("capture_template", capture("partial").put("frame", frameId))
            assertEquals(1, f.captures)
            f.execute("release_frame", JSONObject().put("frame", frameId))
            assertTrue(f.copies.single().isRecycled)
            f.execute("find_images", search("whole"))
            assertEquals(Color.YELLOW, f.templates.last().getPixel(2, 1))
            assertEquals(Point(6, 4), f.sizes.last())
            f.execute("find_images", search("partial"))
            assertEquals(Color.YELLOW, f.templates.last().getPixel(1, 0))
            assertEquals(Point(2, 2), f.sizes.last())
            assertEquals(3, f.captures) // Capture only once to retain, then once for each live search.
            val previous = f.captures
            expectFailure<IllegalArgumentException> { f.execute("capture_template", capture().put("frame", frameId)) }
            assertEquals(previous, f.captures)
        } finally { f.close() }
    }

    @Test fun `captured names work in masks and ordered multi-image searches on one retained picture`() = runTest {
        val f = fixture()
        try {
            f.execute("capture_template", capture("portrait"))
            f.source.eraseColor(Color.WHITE)
            f.execute("capture_template", capture("selection"))
            f.execute("capture_frame", JSONObject().put("frame", frameId))
            val masked = search("portrait").put("mask", size("selection"))
            val response = f.execute("find_image_set", JSONObject().put("images", JSONArray().put(masked).put(search("portrait")))
                .put("frame", frameId))
            assertEquals(2, response.getJSONArray("matches").length())
            assertEquals(3, f.captures)
            assertEquals(Color.RED, f.templates[0].getPixel(0, 0))
            assertSame(f.templates[0], f.templates[1])
            assertEquals(Color.WHITE, f.masks[0]!!.bitmap.getPixel(0, 0))
            f.execute("release_frame", JSONObject().put("frame", frameId))
            assertEquals(Color.RED, f.templates[0].getPixel(0, 0))
        } finally { f.close() }
    }

    @Test fun `failed recapture preserves the prior image and releases its temporary screenshot`() = runTest {
        val f = fixture()
        try {
            f.execute("capture_template", capture())
            f.execute("find_images", search("portrait"))
            val original = f.templates.last()
            f.source.eraseColor(Color.BLUE)
            // Initial admission, acquired-frame check, then pre-publication check.
            f.failAtCheckpoint = f.checkpoints + 3
            expectFailure<CancellationException> { f.execute("capture_template", capture()) }
            assertTrue(f.copies.all { it.isRecycled })
            assertFalse(original.isRecycled)
            f.failAtCheckpoint = -1
            f.unavailable = true
            expectFailure<IllegalStateException> { f.execute("capture_template", capture()) }
            f.unavailable = false
            f.execute("find_images", search("portrait"))
            assertSame(original, f.templates.last())
            assertEquals(Color.RED, original.getPixel(0, 0))
        } finally { f.close() }
    }

    @Test fun `recapture waits for a suspended search before replacing and recycling its image`() = runTest {
        val f = fixture()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            f.execute("capture_template", capture())
            f.execute("find_images", search("portrait"))
            val original = f.templates.last()
            var held = false
            f.beforeCapture = {
                if (!held) {
                    held = true
                    entered.complete(Unit)
                    release.await()
                }
            }
            val finding = async { f.execute("find_images", search("portrait")) }
            entered.await() // Search has resolved the old template and holds the native mutex.
            f.source.eraseColor(Color.BLUE)
            val replacement = async { f.execute("capture_template", capture()) }
            runCurrent()
            assertFalse(replacement.isCompleted)
            assertFalse(original.isRecycled)
            release.complete(Unit)
            finding.await()
            replacement.await()
            assertSame(original, f.templates.last())
            assertTrue(original.isRecycled) // Only after the search released its turn.
            f.execute("find_images", search("portrait"))
            assertEquals(Color.BLUE, f.templates.last().getPixel(0, 0))
        } finally { release.complete(Unit); f.beforeCapture = {}; f.close() }
    }

    @Test fun `clear waits for an active search then restores the saved image without acquiring pixels`() = runTest {
        val f = fixture()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            f.execute("capture_frame", JSONObject().put("frame", frameId))
            f.execute("capture_template", capture("button"))
            f.execute("find_images", search("button"))
            val original = f.templates.last()
            var held = false
            f.beforeCapture = {
                if (!held) { held = true; entered.complete(Unit); release.await() }
            }
            val finding = async { f.execute("find_images", search("button")) }
            entered.await()
            val capturesBeforeClear = f.captures
            val clearing = async { f.execute("clear_template", JSONObject().put("target", "button")) }
            runCurrent()
            assertFalse(clearing.isCompleted)
            assertFalse(original.isRecycled)
            release.complete(Unit)
            finding.await()
            assertTrue(clearing.await().getBoolean("cleared"))
            assertEquals(capturesBeforeClear + 1, f.captures) // Only the suspended search acquired pixels.
            assertTrue(original.isRecycled)
            val captured = f.execute("frame_pixels", JSONObject().put("frame", frameId)
                .put("points", JSONArray().put(JSONArray().put(0).put(0))))
            assertEquals(0xFF0000, captured.getJSONArray("colors").getInt(0))
            assertFalse(f.execute("clear_template", JSONObject().put("target", "button")).getBoolean("cleared"))
            assertFalse(f.execute("clear_template", JSONObject().put("target", "color")).getBoolean("cleared"))
            f.execute("find_images", search("button"))
            assertEquals(Color.GREEN, f.templates.last().getPixel(0, 0))
        } finally { release.complete(Unit); f.beforeCapture = {}; f.close() }
    }

    @Test fun `clearing a runtime-only name fails subsequent searches until it is captured again`() = runTest {
        val f = fixture()
        try {
            f.execute("capture_template", capture())
            assertTrue(f.execute("clear_template", JSONObject().put("target", "portrait")).getBoolean("cleared"))
            val count = f.captures
            expectFailure<IllegalArgumentException> { f.execute("find_images", search("portrait")) }
            assertEquals(count, f.captures)
            f.source.eraseColor(Color.BLUE)
            f.execute("capture_template", capture())
            f.execute("find_images", search("portrait"))
            assertEquals(Color.BLUE, f.templates.last().getPixel(0, 0))
            for (request in listOf(JSONObject(), JSONObject().put("target", ""),
                    JSONObject().put("target", "portrait").put("extra", true))) {
                expectFailure<IllegalArgumentException> { f.execute("clear_template", request) }
            }
        } finally { f.close() }
    }

    @Test fun `bad names regions frame handles and non-image collisions fail before capture`() = runTest {
        val f = fixture()
        try {
            for (request in listOf(capture(""), capture(" "), capture("x".repeat(161)), capture("bad\u0000name"),
                    capture("color"), capture(crop = Rect(0, 0, 7, 4)), capture(crop = Rect(2, 2, 2, 3)),
                    capture().put("frame", "bad"), capture().put("frame", frameId), capture().put("unexpected", true))) {
                expectFailure<IllegalArgumentException> { f.execute("capture_template", request) }
            }
            assertEquals(0, f.captures)
            f.capabilities.close()
            expectFailure<IllegalStateException> { f.execute("capture_template", capture()) }
            assertEquals(0, f.captures)
        } finally { f.close() }
    }

    @Test fun `live template captures do not consume the retained-frame allowance and a new run has no captures`() = runTest {
        val f = fixture()
        try {
            for (index in 1..8) f.execute("capture_frame", JSONObject().put("frame", index.toString().repeat(32)))
            f.execute("capture_template", capture())
            assertEquals(9, f.captures)
            assertFalse(f.copies.take(8).any { it.isRecycled })
            assertTrue(f.copies.last().isRecycled)
            val next = fixture()
            try {
                expectFailure<IllegalArgumentException> { next.execute("find_images", search("portrait")) }
                next.execute("find_images", search("button"))
                assertEquals(Color.GREEN, next.templates.last().getPixel(0, 0))
            } finally { next.close() }
        } finally { f.close() }
    }

    private suspend fun TestScope.fixture(): Fixture {
        val f = Fixture()
        val saved = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        f.savedBytes = ByteArrayOutputStream().also { saved.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        saved.recycle()
        val recorder = mock<DisplayRecorder>()
        whenever(recorder.acquireLatestBitmapCopy()) doSuspendableAnswer {
            f.beforeCapture()
            f.captures++
            if (f.unavailable) null else checkNotNull(f.source.copy(Bitmap.Config.ARGB_8888, false)).also { f.copies.add(it) }
        }
        val detector = mock<ImageDetector>()
        fun record(image: Bitmap, width: Int, height: Int, region: Rect): DetectionResult {
            assertFalse(image.isRecycled)
            f.templates.add(image)
            f.sizes.add(Point(width, height))
            return DetectionResult(true, .9, Point(region.left + width / 2, region.top + height / 2), Point(width, height))
        }
        whenever(detector.findImages(any(), any(), any(), any(), any(), anyOrNull(), any(), any(), any(), anyOrNull(), any(), any())).thenAnswer {
            f.masks.add(it.getArgument<ImageMatchMask?>(9))
            listOf(record(it.getArgument(0), it.getArgument(1), it.getArgument(2), it.getArgument(3)))
        }
        whenever(detector.detectImage(any(), any(), any(), any(), any())).thenAnswer {
            record(it.getArgument(0), it.getArgument(1), it.getArgument(2), it.getArgument(3))
        }
        f.capabilities = ScreenProofCapabilities(recorder, mock<AndroidActionExecutor>(), UnconfinedTestDispatcher(testScheduler),
            null, null, Rect(0, 0, 6, 4), Point(6, 4),
            ownedImageTargets = listOf(AdvancedImageTarget("button", "Saved", f.savedBytes,
                geometry = AdvancedImageGeometry(3, 2, AdvancedScreenRect(0, 0, 1, 1)))),
            ownedColorTargets = listOf(AdvancedColorTarget("color", "Color", 0xFF0000, 3, 2, AdvancedScreenRect(0, 0, 1, 1))),
            referenceLayout = AdvancedReferenceLayout(3, 2), detectorFactory = { detector }, ensureSessionUsable = {
                f.checkpoints++
                if (f.checkpoints == f.failAtCheckpoint) throw CancellationException("Cancelled before publication")
            })
        f.capabilities.initialize()
        return f
    }

    private class Fixture {
        lateinit var capabilities: ScreenProofCapabilities
        lateinit var savedBytes: ByteArray
        val source = Bitmap.createBitmap(6, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val copies = mutableListOf<Bitmap>()
        val templates = mutableListOf<Bitmap>()
        val sizes = mutableListOf<Point>()
        val masks = mutableListOf<ImageMatchMask?>()
        var captures = 0
        var unavailable = false
        var checkpoints = 0
        var failAtCheckpoint = -1
        var beforeCapture: suspend () -> Unit = {}
        suspend fun execute(operation: String, request: JSONObject) = JSONObject(capabilities.execute(operation, request.toString()))
        suspend fun close() { capabilities.close(); if (!source.isRecycled) source.recycle() }
    }

    private suspend inline fun <reified T : Throwable> expectFailure(block: suspend () -> Unit) {
        try { block(); fail("Expected ${T::class.simpleName}") }
        catch (error: Throwable) { if (error !is T) throw error }
    }
}
