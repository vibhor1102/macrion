/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenImageSearchTest {
    private fun request() = JSONObject().put("target", "button").put("similarity", 0.7).put("scale", 1.0)
        .put("color_tolerance", JSONObject.NULL).put("limit", 256)
    private val geometry = AdvancedImageGeometry(100, 80, AdvancedScreenRect(0, 0, 10, 8), AdvancedScreenRect(10, 10, 60, 60))

    private fun layout(width: Int, height: Int, policy: String = "shorter_edge", anchor: String = "center",
                       viewport: Rect = Rect(0, 0, width, height)) = JSONObject()
        .put("deviceWidth", width).put("deviceHeight", height).put("policy", policy).put("anchor", anchor)
        .put("viewport", JSONObject().put("left", viewport.left).put("top", viewport.top)
            .put("right", viewport.right).put("bottom", viewport.bottom))

    @Test fun `fit policy maps template pixels and saved search region together`() {
        val mapped = resolveScreenImageSearch(request().put("layout", layout(240, 240, "fit")), geometry, 10, 8, 240, 240)
        assertEquals(24, mapped.width)
        assertEquals(19, mapped.height)
        assertEquals(Rect(24, 48, 144, 168), mapped.region)
        val secondDevice = AdvancedImageGeometry(200, 160, AdvancedScreenRect(0, 0, 20, 16), AdvancedScreenRect(20, 20, 120, 120))
        val rebased = resolveScreenImageSearch(request().put("layout", layout(240, 240, "fit")), secondDevice, 20, 16, 240, 240)
        assertEquals(mapped.width, rebased.width)
        assertEquals(mapped.height, rebased.height)
        assertEquals(mapped.region, rebased.region)
    }

    @Test fun `anchors and explicit viewport apply to both template size and default region`() {
        val left = resolveScreenImageSearch(request().put("layout", layout(240, 160, anchor = "left")), geometry, 10, 8, 240, 160)
        val right = resolveScreenImageSearch(request().put("layout", layout(240, 160, anchor = "right")), geometry, 10, 8, 240, 160)
        assertEquals(Rect(20, 20, 120, 120), left.region)
        assertEquals(Rect(60, 20, 160, 120), right.region)
        val viewport = layout(400, 300, viewport = Rect(100, 100, 340, 260))
        val mapped = resolveScreenImageSearch(request().put("layout", viewport), geometry, 10, 8, 400, 300)
        assertEquals(20, mapped.width)
        assertEquals(Rect(140, 120, 240, 220), mapped.region)
        val explicit = request().put("layout", viewport).put("region", JSONObject()
            .put("left", 0).put("top", 0).put("right", 100).put("bottom", 100))
        assertEquals(Rect(0, 0, 100, 100), resolveScreenImageSearch(explicit, geometry, 10, 8, 400, 300).region)
    }

    @Test fun `malformed and stale layouts fail before they can affect a search`() {
        for ((key, value) in listOf("deviceWidth" to 1, "deviceHeight" to true, "policy" to "stretch", "anchor" to "middle",
            "viewport" to JSONObject.NULL, "extra" to 1)) {
            try {
                resolveScreenImageSearch(request().put("layout", layout(240, 160).put(key, value)), geometry, 10, 8, 240, 160)
                fail("Accepted invalid layout $key")
            } catch (_: RuntimeException) { }
        }
    }

    @Test fun `shorter edge scaling maps template size and centered search geometry together`() {
        val mapped = resolveScreenImageSearch(request(), geometry, 10, 8, 240, 160)
        assertEquals(20, mapped.width)
        assertEquals(16, mapped.height)
        assertEquals(Rect(40, 20, 140, 120), mapped.region)
        val variant = resolveScreenImageSearch(request().put("scale", 0.5), geometry, 10, 8, 240, 160)
        assertEquals(10, variant.width)
        assertEquals(8, variant.height)
        assertEquals(mapped.region, variant.region)
    }

    @Test fun `explicit regions stay in actual pixels and tolerance is independent of similarity`() {
        val args = request().put("similarity", 0.83).put("color_tolerance", 4.5)
            .put("region", JSONObject().put("left", 5).put("top", 7).put("right", 60).put("bottom", 50))
        val mapped = resolveScreenImageSearch(args, geometry, 10, 8, 240, 160)
        assertEquals(Rect(5, 7, 60, 50), mapped.region)
        assertEquals(0.83, mapped.similarity, 0.0)
        assertEquals(4.5, mapped.colorTolerance!!, 0.0)
        assertEquals(20, mapped.width)
    }

    @Test fun `invalid matching options fail instead of being coerced`() {
        for ((key, value) in listOf("similarity" to true, "similarity" to 0, "similarity" to 1.1,
                "scale" to 0, "scale" to 17, "scale" to "1", "color_tolerance" to false,
                "color_tolerance" to -1, "color_tolerance" to 101, "limit" to 1.5, "limit" to 257,
                "frame" to "invalid", "unsupported" to 1)) {
            try { resolveScreenImageSearch(request().put(key, value), geometry, 10, 8, 100, 80); fail("Accepted $key=$value") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun `too small valid region is ordinary absence and orientation mismatch fails clearly`() {
        val region = JSONObject().put("left", 0).put("top", 0).put("right", 2).put("bottom", 2)
        assertEquals(Rect(0, 0, 2, 2), resolveScreenImageSearch(request().put("region", region), geometry, 10, 8, 100, 80).region)
        try { resolveScreenImageSearch(request(), geometry, 10, 8, 80, 100); fail("Accepted mismatched orientation") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun `host live search and retained searches use distinct pictures and balanced pins`() = runTest {
        val fixture = fixture()
        try {
            val id = "1".repeat(32)
            fixture.execute("capture_frame", JSONObject().put("frame", id))
            fixture.source.eraseColor(Color.BLUE)
            val live = fixture.execute("find_images", request())
            val retained = fixture.execute("find_images", request().put("frame", id))
            fixture.execute("find_images", request().put("frame", id).put("limit", 1).put("color_tolerance", 3.0))
            assertEquals(listOf(Color.BLUE, Color.RED, Color.RED), fixture.observed)
            assertEquals(2, fixture.captures)
            assertEquals(3, fixture.releases)
            assertEquals(100, live.getInt("width"))
            val hit = retained.getJSONArray("matches").getJSONObject(0)
            assertEquals(10, hit.getInt("left"))
            assertEquals(20, hit.getInt("top"))
            assertEquals(20, hit.getInt("right"))
            assertEquals(28, hit.getInt("bottom"))
            assertEquals(0.9, hit.getDouble("score"), 0.0)
            fixture.execute("release_frame", JSONObject().put("frame", id))
            try { fixture.execute("find_images", request().put("frame", id)); fail("Read released Frame") }
            catch (_: IllegalArgumentException) { }
            assertEquals(2, fixture.captures)
        } finally { fixture.close() }
    }

    @Test fun `host search failure releases native pin without releasing the retained picture`() = runTest {
        val fixture = fixture()
        try {
            val id = "1".repeat(32)
            fixture.execute("capture_frame", JSONObject().put("frame", id))
            fixture.failSearch = true
            try { fixture.execute("find_images", request().put("frame", id)); fail("Expected engine failure") }
            catch (_: IllegalStateException) { }
            assertEquals(1, fixture.releases)
            fixture.failSearch = false
            fixture.execute("find_images", request().put("frame", id))
            assertEquals(listOf(Color.RED, Color.RED), fixture.observed)
            assertEquals(2, fixture.releases)
            assertEquals(1, fixture.captures)
        } finally { fixture.close() }
    }

    @Test fun `host rejects invalid options before capture and too small region returns empty`() = runTest {
        val fixture = fixture()
        try {
            try { fixture.execute("find_images", request().put("similarity", false)); fail("Invalid option accepted") }
            catch (_: IllegalArgumentException) { }
            assertEquals(0, fixture.captures)
            val result = fixture.execute("find_images", request().put("region", JSONObject()
                .put("left", 0).put("top", 0).put("right", 1).put("bottom", 1)))
            assertEquals(0, result.getJSONArray("matches").length())
            assertEquals(emptyList<Int>(), fixture.observed)
        } finally { fixture.close() }
    }

    private suspend fun TestScope.fixture(): Fixture {
        val fixture = Fixture(Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) })
        val image = Bitmap.createBitmap(10, 8, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        image.recycle()
        val recorder = mock<DisplayRecorder>()
        whenever(recorder.acquireLatestBitmap()).thenAnswer { fixture.captures++; fixture.source }
        val detector = mock<ImageDetector>()
        whenever(detector.setScreenBitmap(any(), any())).thenAnswer { fixture.active = it.getArgument(0); Unit }
        whenever(detector.releaseScreenBitmap(any())).thenAnswer { fixture.releases++; Unit }
        whenever(detector.findImages(any(), any(), any(), any(), any(), anyOrNull(), any())).thenAnswer {
            fixture.observed.add(fixture.active!!.getPixel(0, 0))
            if (fixture.failSearch) error("Synthetic engine failure")
            listOf(DetectionResult(true, 0.9, Point(15, 24), Point(10, 8)))
        }
        fixture.capabilities = ScreenProofCapabilities(recorder, mock<AndroidActionExecutor>(), UnconfinedTestDispatcher(testScheduler),
            null, null, Rect(0, 0, 100, 80), Point(100, 80),
            ownedImageTargets = listOf(AdvancedImageTarget("button", "Button", bytes, geometry = geometry)),
            detectorFactory = { detector }, ensureSessionUsable = {})
        fixture.capabilities.initialize()
        return fixture
    }

    private class Fixture(val source: Bitmap) {
        lateinit var capabilities: ScreenProofCapabilities
        var active: Bitmap? = null
        var captures = 0
        var releases = 0
        var failSearch = false
        val observed = mutableListOf<Int>()
        suspend fun execute(operation: String, args: JSONObject) = JSONObject(capabilities.execute(operation, args.toString()))
        suspend fun close() { capabilities.close(); source.recycle() }
    }
}
