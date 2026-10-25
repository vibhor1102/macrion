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
import io.github.vibhor1102.macrion.core.detection.ImageMatchMethod
import io.github.vibhor1102.macrion.core.detection.ImageMatchMask
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.json.JSONArray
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
    private fun imageSet(vararg requests: JSONObject) = JSONObject().put("images", JSONArray(requests.toList()))
    private fun oneImage() = request().put("limit", 1)
    private val geometry = AdvancedImageGeometry(100, 80, AdvancedScreenRect(0, 0, 10, 8), AdvancedScreenRect(10, 10, 60, 60))
    private fun maskSpec(scale: Double = 1.0) = JSONObject().put("target", "other").put("scale", scale)

    @Test fun `rotation preflight and matching share native canvas dimensions and independent mask angles`() = runTest {
        val fixture = fixture()
        try {
            val angle = Math.PI / 2
            fun options() = oneImage().put("rotation", angle).put("mask", maskSpec().put("rotation", -angle))
            val size = fixture.execute("template_size", JSONObject().put("target", "button").put("scale", 1.0)
                .put("rotation", angle).put("mask", maskSpec().put("rotation", -angle)))
            assertEquals(9, size.getInt("width"))
            assertEquals(11, size.getInt("height"))
            assertEquals(0, fixture.captures)
            assertEquals(0, fixture.pins)
            val hit = fixture.execute("find_images", options()).getJSONArray("matches").getJSONObject(0)
            assertEquals(9, hit.getInt("right") - hit.getInt("left"))
            assertEquals(11, hit.getInt("bottom") - hit.getInt("top"))
            val mask = fixture.masks.single()!!
            assertEquals(10, mask.scaledWidth)
            assertEquals(8, mask.scaledHeight)
            assertEquals(-angle, mask.rotation, 0.0)
            val id = "7".repeat(32)
            fixture.execute("capture_frame", JSONObject().put("frame", id))
            fixture.execute("find_image_set", imageSet(options(), oneImage()).put("frame", id))
            assertEquals(listOf(Point(10, 8), Point(10, 8), Point(10, 8)), fixture.templateSizes)
            assertEquals(listOf(angle, angle, 0.0), fixture.rotations)
            assertTrue(fixture.geometryCalls.containsAll(listOf(Triple(10, 8, angle), Triple(10, 8, -angle))))
            assertEquals(2, fixture.captures)
            fixture.execute("release_frame", JSONObject().put("frame", id))
        } finally { fixture.close() }
    }

    @Test fun `only the final rotated canvas must fit the display and both stages retain pixel budgets`() {
        val angle = Math.PI / 2
        val calls = mutableListOf<Triple<Int, Int, Double>>()
        val size = resolveScreenTemplateGeometry(request().put("rotation", angle), null, 20, 4, 10, 80,
            rotationSize = { width, height, rotation -> calls.add(Triple(width, height, rotation)); Point(5, 21) })
        assertEquals(listOf(Triple(20, 4, angle)), calls)
        assertEquals(Point(5, 21), Point(size.width, size.height))
        assertEquals(Point(20, 4), Point(size.scaledWidth, size.scaledHeight))
        try {
            resolveScreenTemplateGeometry(request().put("rotation", angle), null, 20, 4, 10, 10,
                rotationSize = { _, _, _ -> Point(5, 21) })
            fail("Accepted offscreen canvas")
        } catch (_: IllegalArgumentException) { }
        try {
            resolveScreenTemplateGeometry(request().put("rotation", angle), null, 20, 4, 100, 80,
                rotationSize = { _, _, _ -> Point(4000, 4000) })
            fail("Accepted native canvas beyond budget")
        } catch (_: IllegalStateException) { }
        var nativeCalled = false
        try {
            resolveScreenTemplateGeometry(request().put("rotation", angle), null, 4000, 4000, 4000, 4000,
                rotationSize = { _, _, _ -> nativeCalled = true; Point(1, 1) })
            fail("Accepted intermediate pixels beyond budget")
        } catch (_: IllegalArgumentException) { }
        assertFalse(nativeCalled)
    }

    @Test fun `session invalidation between rotated image and mask preflight prevents further native geometry`() = runTest {
        val fixture = fixture()
        try {
            fixture.beforeGeometry = { fixture.checkpoint = { throw CancellationException("Session invalidated") } }
            val options = JSONObject().put("target", "button").put("scale", 1.0).put("rotation", Math.PI / 2)
                .put("mask", maskSpec().put("rotation", Math.PI / 2))
            try { fixture.execute("template_size", options); fail("Ignored invalidation") }
            catch (_: CancellationException) { }
            assertEquals(1, fixture.geometryCalls.size)
            assertEquals(0, fixture.captures)
            fixture.beforeGeometry = {}
            fixture.checkpoint = {}
            val size = fixture.execute("template_size", options)
            assertEquals(9, size.getInt("width"))
            assertEquals(11, size.getInt("height"))
        } finally { fixture.checkpoint = {}; fixture.close() }
    }

    @Test fun `invalid rotations mismatched masks and native preflight failures do not capture pixels`() = runTest {
        val fixture = fixture()
        try {
            for (value in listOf(true, "90", JSONObject.NULL)) {
                for ((operation, query) in listOf("find_images" to request().put("rotation", value),
                        "find_image_set" to imageSet(oneImage(), oneImage().put("rotation", value)),
                        "template_size" to JSONObject().put("target", "button").put("scale", 1.0).put("rotation", value),
                        "template_size" to JSONObject().put("target", "button").put("scale", 1.0)
                            .put("mask", maskSpec().put("rotation", value)))) {
                    try { fixture.execute(operation, query); fail("Accepted $query") }
                    catch (_: IllegalArgumentException) { }
                }
            }
            try { fixture.execute("find_images", oneImage().put("rotation", Math.PI / 2).put("mask", maskSpec())); fail("Inherited mask rotation") }
            catch (_: IllegalArgumentException) { }
            fixture.beforeGeometry = { error("Synthetic geometry failure") }
            try { fixture.execute("find_images", oneImage().put("rotation", 1.0)); fail("Ignored geometry failure") }
            catch (_: IllegalStateException) { }
            assertEquals(0, fixture.captures)
            assertEquals(0, fixture.pins)
            fixture.beforeGeometry = {}
            fixture.execute("find_images", oneImage().put("rotation", 1.0))
            assertEquals(1, fixture.captures)
        } finally { fixture.close() }
    }

    @Test fun `thresholds are independent per image and mask without changing preflight dimensions`() = runTest {
        val fixture = fixture()
        try {
            val mask = maskSpec().put("grayscale", true).put("threshold", 0.5)
            val size = fixture.execute("template_size", JSONObject().put("target", "button").put("scale", 1.0).put("mask", mask))
            assertEquals(10, size.getInt("width"))
            assertEquals(8, size.getInt("height"))
            assertEquals(0, fixture.captures)
            fixture.execute("find_images", oneImage().put("threshold", 127.9).put("mask", mask))
            assertEquals(listOf(127.9), fixture.thresholds)
            assertEquals(0.5, fixture.masks.single()!!.threshold, 0.0)
            val id = "6".repeat(32)
            fixture.execute("capture_frame", JSONObject().put("frame", id))
            fixture.execute("find_image_set", imageSet(oneImage().put("threshold", 0.5), oneImage()).put("frame", id))
            assertEquals(listOf(127.9, 0.5, 0.0), fixture.thresholds)
            assertEquals(2, fixture.captures)
            fixture.execute("release_frame", JSONObject().put("frame", id))
        } finally { fixture.close() }
    }

    @Test fun `invalid image and mask thresholds reject the entire query before capture`() = runTest {
        val fixture = fixture()
        try {
            for (value in listOf(true, "127", JSONObject.NULL, -1, 256, 1e300)) {
                for ((operation, query) in listOf("find_images" to request().put("threshold", value),
                        "find_image_set" to imageSet(oneImage(), oneImage().put("threshold", value)),
                        "find_images" to request().put("mask", maskSpec().put("threshold", value)),
                        "template_size" to JSONObject().put("target", "button").put("scale", 1.0)
                            .put("mask", maskSpec().put("threshold", value)))) {
                    try { fixture.execute(operation, query); fail("Accepted $query") }
                    catch (_: IllegalArgumentException) { }
                }
            }
            assertEquals(0, fixture.captures)
            assertTrue(fixture.thresholds.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun `axis overrides replace uniform scale before portable sizing and leave the search area unchanged`() {
        val options = request().put("scale", 2.0).put("scale_x", 3.0).put("scale_y", 0.5)
        val mapped = resolveScreenImageSearch(options, geometry, 10, 8, 240, 160)
        assertEquals(60, mapped.width)
        assertEquals(8, mapped.height)
        assertEquals(Rect(40, 20, 140, 120), mapped.region)
        val otherCapture = AdvancedImageGeometry(200, 160, AdvancedScreenRect(0, 0, 20, 16), AdvancedScreenRect(20, 20, 120, 120))
        val rebased = resolveScreenImageSearch(options, otherCapture, 20, 16, 240, 160)
        assertEquals(mapped.width, rebased.width)
        assertEquals(mapped.height, rebased.height)
        assertEquals(mapped.region, rebased.region)
        val inspected = resolveScreenTemplateGeometry(options, geometry, 10, 8, 240, 160)
        assertEquals(mapped.width, inspected.width)
        assertEquals(mapped.height, inspected.height)
        // Effective geometry bounds allocation; a large factor on a small asset is valid.
        assertEquals(32, resolveScreenTemplateGeometry(request().put("scale_x", 32.0), null, 1, 1, 100, 80).width)
        assertEquals(32, resolveScreenTemplateGeometry(request().put("scale", 32.0), null, 1, 1, 100, 80).width)
    }

    @Test fun `axis geometry is shared by preflight live retained and masked image sets`() = runTest {
        val fixture = fixture()
        try {
            fun options() = oneImage().put("scale", 2.0).put("scale_x", 3.0).put("scale_y", 0.5)
                .put("mask", maskSpec().put("scale_x", 3.0).put("scale_y", 0.5))
            val size = fixture.execute("template_size", JSONObject().put("target", "button").put("scale", 2.0)
                .put("scale_x", 3.0).put("scale_y", 0.5).put("mask", maskSpec().put("scale_x", 3.0).put("scale_y", 0.5)))
            assertEquals(30, size.getInt("width"))
            assertEquals(4, size.getInt("height"))
            assertEquals(0, fixture.captures)
            fixture.execute("find_images", options())
            val id = "5".repeat(32)
            fixture.execute("capture_frame", JSONObject().put("frame", id))
            fixture.execute("find_image_set", imageSet(options(), oneImage()).put("frame", id))
            assertEquals(listOf(Point(30, 4), Point(30, 4), Point(10, 8)), fixture.templateSizes)
            assertEquals(listOf(true, true, false), fixture.masks.map { it != null })
            assertEquals(2, fixture.captures)
            fixture.execute("release_frame", JSONObject().put("frame", id))
        } finally { fixture.close() }
    }

    @Test fun `invalid axes reject complete searches and mask preflight before capture`() = runTest {
        val fixture = fixture()
        try {
            for (key in listOf("scale_x", "scale_y")) for (value in listOf(true, "2", 0, -1, JSONObject.NULL, 1e300, 0.001)) {
                for ((operation, query) in listOf("find_images" to request().put(key, value),
                        "find_image_set" to imageSet(oneImage(), oneImage().put(key, value)),
                        "template_size" to JSONObject().put("target", "button").put("scale", 1.0).put(key, value),
                        "template_size" to JSONObject().put("target", "button").put("scale", 1.0)
                            .put("mask", maskSpec().put(key, value)))) {
                    try { fixture.execute(operation, query); fail("Accepted $query") }
                    catch (_: IllegalArgumentException) { }
                }
            }
            assertEquals(0, fixture.captures)
            assertTrue(fixture.templateSizes.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun `mask geometry is checked without capture and forwarded per retained input`() = runTest {
        val fixture = fixture()
        try {
            val mask = maskSpec(2.0).put("grayscale", true)
            val size = fixture.execute("template_size", JSONObject().put("target", "button").put("scale", 2.0).put("mask", mask))
            assertEquals(20, size.getInt("width"))
            assertEquals(16, size.getInt("height"))
            assertEquals(0, fixture.captures)
            fixture.execute("find_images", request().put("scale", 2.0).put("mask", mask))
            assertTrue(fixture.masks.single()!!.grayscale)
            assertEquals(10, fixture.masks.single()!!.bitmap.width)
            assertEquals(1, fixture.captures)
            val id = "4".repeat(32)
            fixture.execute("capture_frame", JSONObject().put("frame", id))
            fixture.execute("find_image_set", imageSet(oneImage().put("mask", maskSpec()), oneImage()).put("frame", id))
            assertNotNull(fixture.masks[1])
            assertNull(fixture.masks[2])
            assertEquals(2, fixture.captures)
            fixture.execute("release_frame", JSONObject().put("frame", id))
        } finally { fixture.close() }
    }

    @Test fun `malformed missing and mismatched masks fail before any capture including preflight`() = runTest {
        val fixture = fixture()
        try {
            val invalid = listOf("other", maskSpec(2.0), maskSpec().put("target", "missing"),
                maskSpec().put("grayscale", 1), maskSpec().put("extra", true), JSONObject().put("target", "other"))
            for (mask in invalid) {
                for ((operation, query) in listOf("find_images" to request().put("mask", mask),
                        "find_image_set" to imageSet(oneImage(), oneImage().put("mask", mask)),
                        "template_size" to JSONObject().put("target", "button").put("scale", 1.0).put("mask", mask))) {
                    try { fixture.execute(operation, query); fail("Accepted $query") }
                    catch (_: IllegalArgumentException) { }
                }
            }
            // Scaling the parent never silently scales a plain/default mask.
            try { fixture.execute("find_images", request().put("scale", 2.0).put("mask", maskSpec())); fail("Auto-fitted mask") }
            catch (_: IllegalArgumentException) { }
            assertEquals(0, fixture.captures)
            assertEquals(0, fixture.pins)
            assertTrue(fixture.masks.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun `matching controls reach individual multi-template and retained searches independently`() = runTest {
        val fixture = fixture()
        try {
            fixture.execute("find_images", request())
            assertEquals(listOf(ImageMatchMethod.CCOEFF to false), fixture.methods)
            fixture.execute("find_image_set", imageSet(
                oneImage().put("method", "ccorr").put("grayscale", true),
                oneImage().put("method", "sqdiff").put("grayscale", false)))
            assertEquals(listOf(ImageMatchMethod.CCOEFF to false, ImageMatchMethod.CCORR to true,
                ImageMatchMethod.SQDIFF to false), fixture.methods)
            assertEquals(2, fixture.captures)
            val id = "3".repeat(32)
            fixture.execute("capture_frame", JSONObject().put("frame", id))
            fixture.execute("find_images", request().put("frame", id).put("method", "sqdiff").put("grayscale", true))
            assertEquals(ImageMatchMethod.SQDIFF to true, fixture.methods.last())
            assertEquals(3, fixture.captures)
            fixture.execute("release_frame", JSONObject().put("frame", id))
        } finally { fixture.close() }
    }

    @Test fun `invalid method and color controls reject an entire query before capturing pixels`() = runTest {
        val fixture = fixture()
        try {
            val invalid = listOf(request().put("method", "unknown"), request().put("method", 1),
                request().put("method", JSONObject.NULL), request().put("grayscale", 1),
                request().put("grayscale", "false"), request().put("grayscale", JSONObject.NULL))
            for (options in invalid) {
                for ((operation, query) in listOf("find_images" to options, "find_image_set" to imageSet(oneImage(), options))) {
                    try { fixture.execute(operation, query); fail("Accepted $query") }
                    catch (_: IllegalArgumentException) { }
                }
            }
            assertEquals(0, fixture.captures)
            assertEquals(0, fixture.pins)
            assertTrue(fixture.methods.isEmpty())
        } finally { fixture.close() }
    }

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

    @Test fun `template inspection does not depend on the saved search region being visible`() {
        val cropped = AdvancedImageGeometry(100, 80, AdvancedScreenRect(0, 0, 10, 8), AdvancedScreenRect(0, 0, 5, 5))
        val options = request().put("layout", layout(100, 99))
        val inspected = resolveScreenTemplateGeometry(options, cropped, 10, 8, 100, 99)
        assertEquals(12, inspected.width)
        assertEquals(10, inspected.height)
        try { resolveScreenImageSearch(options, cropped, 10, 8, 100, 99); fail("Expected invisible search region") }
        catch (_: IllegalArgumentException) { }
    }

    @Test fun `rounding cannot push a template past the native pixel budget`() {
        for (options in listOf(request().put("scale", 1.00025),
                request().put("scale_x", 1.00025).put("scale_y", 1.00025))) {
            try {
                resolveScreenTemplateGeometry(options, null, 2000, 2096, 4000, 4000)
                fail("Rounded image exceeded the pixel budget")
            } catch (error: IllegalArgumentException) {
                assertTrue(error.message.orEmpty().contains("pixel budget"))
            }
        }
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

    @Test fun `template preflight reports exact matcher geometry without taking or pinning a picture`() = runTest {
        val fixture = fixture(Point(240, 160))
        try {
            val options = layout(240, 160, viewport = Rect(20, 0, 220, 160))
            val info = fixture.execute("template_size", JSONObject().put("target", "button").put("scale", 1.13).put("layout", options))
            assertEquals(23, info.getInt("width"))
            assertEquals(18, info.getInt("height"))
            assertEquals(240, info.getInt("frameWidth"))
            assertEquals(160, info.getInt("frameHeight"))
            assertEquals(0, fixture.captures)
            assertEquals(0, fixture.pins)
            assertTrue(fixture.observed.isEmpty())

            fixture.execute("find_images", request().put("scale", 1.13).put("layout", options))
            assertEquals(listOf(Point(info.getInt("width"), info.getInt("height"))), fixture.templateSizes)
            assertEquals(1, fixture.captures)
        } finally { fixture.close() }
    }

    @Test fun `retained template inspection rejects released frames without acquiring a replacement`() = runTest {
        val fixture = fixture()
        val id = "1".repeat(32)
        val query = JSONObject().put("target", "button").put("scale", 1.0).put("frame", id)
        try {
            fixture.execute("capture_frame", JSONObject().put("frame", id))
            val info = fixture.execute("template_size", query)
            assertEquals(10, info.getInt("width"))
            assertEquals(8, info.getInt("height"))
            assertEquals(0, fixture.pins)
            fixture.execute("release_frame", JSONObject().put("frame", id))
            try { fixture.execute("template_size", query); fail("Inspected released Frame") }
            catch (_: IllegalArgumentException) { }
            assertEquals(1, fixture.captures)
        } finally { fixture.close() }
    }

    @Test fun `invalid preflight input never captures or invokes the matcher`() = runTest {
        val fixture = fixture()
        try {
            for ((key, value) in listOf("target" to "unknown", "scale" to false, "scale" to 0,
                    "scale" to 17, "frame" to "missing", "layout" to JSONObject.NULL,
                    "region" to JSONObject(), "similarity" to 0.8)) {
                val query = JSONObject().put("target", "button").put("scale", 1.0).put(key, value)
                try { fixture.execute("template_size", query); fail("Accepted $key=$value") }
                catch (_: IllegalArgumentException) { }
            }
            fixture.checkpoint = { throw CancellationException("Stopped before preflight") }
            try { fixture.execute("template_size", JSONObject().put("target", "button").put("scale", 1.0)); fail("Ignored Stop") }
            catch (_: CancellationException) { }
            assertEquals(0, fixture.captures)
            assertEquals(0, fixture.pins)
            assertTrue(fixture.observed.isEmpty())
        } finally { fixture.checkpoint = {}; fixture.close() }
    }

    @Test fun `multi-template host keeps null slots and uses one native picture for the whole set`() = runTest {
        val fixture = fixture()
        try {
            fixture.results.add(emptyList())
            fixture.results.add(listOf(DetectionResult(true, 0.9, Point(15, 24), Point(10, 8))))
            val result = fixture.execute("find_image_set", imageSet(oneImage(), oneImage().put("target", "other")))
            val matches = result.getJSONArray("matches")
            assertEquals(2, matches.length())
            assertTrue(matches.isNull(0))
            assertEquals(10, matches.getJSONObject(1).getInt("left"))
            assertEquals(listOf(Color.RED, Color.RED), fixture.observed)
            assertEquals(1, fixture.captures)
            assertEquals(1, fixture.pins)
            assertEquals(1, fixture.releases)
        } finally { fixture.close() }
    }

    @Test fun `multi-template searches allow overlapping inputs but use each input acceptance settings`() = runTest {
        val fixture = fixture()
        try {
            val result = fixture.execute("find_image_set", imageSet(oneImage().put("similarity", 0.8),
                oneImage().put("similarity", 0.9).put("color_tolerance", 2.0)))
            assertEquals(2, result.getJSONArray("matches").length())
            assertEquals(listOf(0.8 to null, 0.9 to 2.0), fixture.matchingOptions)
            assertEquals(1, fixture.captures)
        } finally { fixture.close() }
    }

    @Test fun `multi-template validates later inputs and shared frame before any capture`() = runTest {
        val fixture = fixture()
        try {
            val invalid = listOf(
                imageSet(), imageSet(*Array(65) { oneImage() }),
                imageSet(oneImage(), oneImage().put("target", "missing")),
                imageSet(oneImage(), oneImage().put("limit", 2)),
                imageSet(oneImage(), oneImage().put("similarity", false)),
                imageSet(oneImage(), oneImage().put("layout", layout(101, 80))),
                imageSet(oneImage(), oneImage().put("frame", "1".repeat(32))),
                imageSet(oneImage()).put("frame", "1".repeat(32)),
                imageSet(oneImage()).put("frame", true),
                imageSet(oneImage()).put("timeout", 5),
            )
            for (request in invalid) {
                try { fixture.execute("find_image_set", request); fail("Accepted $request") }
                catch (_: RuntimeException) { }
            }
            assertEquals(0, fixture.captures)
            assertEquals(0, fixture.pins)
            assertTrue(fixture.observed.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun `too small region leaves an absent slot without skipping the other image`() = runTest {
        val fixture = fixture()
        try {
            val small = oneImage().put("region", JSONObject()
                .put("left", 0).put("top", 0).put("right", 1).put("bottom", 1))
            val matches = fixture.execute("find_image_set", imageSet(small, oneImage())).getJSONArray("matches")
            assertTrue(matches.isNull(0))
            assertFalse(matches.isNull(1))
            assertEquals(1, fixture.observed.size)
            assertEquals(1, fixture.releases)
        } finally { fixture.close() }
    }

    @Test fun `automatic query remains one picture while another capture reuses pooled pixels`() = runTest {
        val fixture = fixture()
        try {
            // Simulate a screenshot acquisition while the matcher has pinned its input.
            fixture.beforeRead = { fixture.source.eraseColor(Color.BLUE) }
            fixture.execute("find_image_set", imageSet(oneImage(), oneImage()))
            assertEquals(listOf(Color.RED, Color.RED), fixture.observed)
            assertTrue(fixture.copies.single().isRecycled)
            assertFalse(fixture.source.isRecycled)
            fixture.beforeRead = {}
            fixture.execute("find_images", request())
            assertEquals(listOf(Color.RED, Color.RED, Color.BLUE), fixture.observed)
            assertEquals(2, fixture.captures)
            assertTrue(fixture.copies.all { it.isRecycled })
        } finally { fixture.close() }
    }

    @Test fun `native pin and search failures release their temporary snapshots`() = runTest {
        for (pinFailure in listOf(true, false)) {
            val fixture = fixture()
            try {
                fixture.failPin = pinFailure
                fixture.failSearch = !pinFailure
                try { fixture.execute("find_images", request()); fail("Expected native failure") }
                catch (_: IllegalStateException) { }
                assertEquals(1, fixture.pins)
                assertEquals(1, fixture.releases)
                assertTrue(fixture.copies.single().isRecycled)
                assertFalse(fixture.source.isRecycled)
                fixture.failPin = false
                fixture.failSearch = false
                fixture.execute("find_images", request())
                assertEquals(2, fixture.releases)
                assertTrue(fixture.copies.all { it.isRecycled })
            } finally { fixture.close() }
        }
    }

    @Test fun `multi-template retained search does not reacquire even after a later engine failure`() = runTest {
        val fixture = fixture()
        try {
            val id = "1".repeat(32)
            fixture.execute("capture_frame", JSONObject().put("frame", id))
            fixture.source.eraseColor(Color.BLUE)
            fixture.failAtSearch = 2
            val query = imageSet(oneImage(), oneImage()).put("frame", id)
            try { fixture.execute("find_image_set", query); fail("Expected second template failure") }
            catch (_: IllegalStateException) { }
            assertEquals(1, fixture.releases)
            assertFalse(fixture.copies.single().isRecycled)
            fixture.failAtSearch = null
            assertEquals(2, fixture.execute("find_image_set", query).getJSONArray("matches").length())
            assertEquals(listOf(Color.RED, Color.RED, Color.RED, Color.RED), fixture.observed)
            assertEquals(1, fixture.captures)
            assertEquals(2, fixture.pins)
            assertEquals(2, fixture.releases)
            fixture.execute("release_frame", JSONObject().put("frame", id))
            assertTrue(fixture.copies.single().isRecycled)
            try { fixture.execute("find_image_set", query); fail("Read closed Frame") }
            catch (_: IllegalArgumentException) { }
            assertEquals(1, fixture.captures)
        } finally { fixture.close() }
    }

    @Test fun `cancellation between templates releases the picture and does not search later templates`() = runTest {
        val fixture = fixture()
        try {
            fixture.checkpoint = { if (fixture.observed.isNotEmpty()) throw CancellationException("Macro stopped") }
            try { fixture.execute("find_image_set", imageSet(oneImage(), oneImage())); fail("Cancellation ignored") }
            catch (_: CancellationException) { }
            assertEquals(1, fixture.observed.size)
            assertEquals(1, fixture.captures)
            assertEquals(1, fixture.pins)
            assertEquals(1, fixture.releases)
            assertTrue(fixture.copies.single().isRecycled)
            fixture.checkpoint = {}
            fixture.execute("find_image_set", imageSet(oneImage(), oneImage()))
            assertEquals(3, fixture.observed.size)
        } finally { fixture.checkpoint = {}; fixture.close() }
    }

    private suspend fun TestScope.fixture(displaySize: Point = Point(100, 80)): Fixture {
        val fixture = Fixture(Bitmap.createBitmap(displaySize.x, displaySize.y, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) })
        val image = Bitmap.createBitmap(10, 8, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        image.recycle()
        val recorder = mock<DisplayRecorder>()
        whenever(recorder.acquireLatestBitmapCopy()).thenAnswer {
            fixture.captures++
            checkNotNull(fixture.source.copy(Bitmap.Config.ARGB_8888, false)).also { fixture.copies.add(it) }
        }
        val detector = mock<ImageDetector>()
        whenever(detector.rotatedTemplateSize(any(), any(), any())).thenAnswer {
            fixture.beforeGeometry()
            val dimensions = Triple(it.getArgument<Int>(0), it.getArgument<Int>(1), it.getArgument<Double>(2))
            fixture.geometryCalls.add(dimensions)
            fixture.rotationSize(dimensions.first, dimensions.second, dimensions.third)
        }
        whenever(detector.setScreenBitmap(any(), any())).thenAnswer {
            fixture.pins++; fixture.active = it.getArgument(0)
            if (fixture.failPin) error("Synthetic pin failure")
            Unit
        }
        whenever(detector.releaseScreenBitmap(any())).thenAnswer {
            assertFalse(it.getArgument<Bitmap>(0).isRecycled)
            fixture.releases++; Unit
        }
        whenever(detector.findImages(any(), any(), any(), any(), any(), anyOrNull(), any(), any(), any(), anyOrNull(), any(), any())).thenAnswer {
            fixture.beforeRead()
            fixture.observed.add(fixture.active!!.getPixel(0, 0))
            fixture.matchingOptions.add(it.getArgument<Double>(4) to it.getArgument<Double?>(5))
            fixture.methods.add(it.getArgument<ImageMatchMethod>(7) to it.getArgument<Boolean>(8))
            fixture.masks.add(it.getArgument<ImageMatchMask?>(9))
            fixture.thresholds.add(it.getArgument<Double>(10))
            val scaled = Point(it.getArgument<Int>(1), it.getArgument<Int>(2))
            val rotation = it.getArgument<Double>(11)
            fixture.rotations.add(rotation)
            fixture.templateSizes.add(scaled)
            val size = if (rotation == 0.0) scaled else fixture.rotationSize(scaled.x, scaled.y, rotation)
            if (fixture.failSearch || fixture.failAtSearch == fixture.observed.size) error("Synthetic engine failure")
            val region = it.getArgument<Rect>(3)
            fixture.results.removeFirstOrNull() ?: listOf(DetectionResult(true, 0.9,
                Point(region.left + size.x / 2, region.top + 10 + size.y / 2), size))
        }
        fixture.capabilities = ScreenProofCapabilities(recorder, mock<AndroidActionExecutor>(), UnconfinedTestDispatcher(testScheduler),
            null, null, Rect(0, 0, displaySize.x, displaySize.y), displaySize,
            ownedImageTargets = listOf(AdvancedImageTarget("button", "Button", bytes, geometry = geometry),
                AdvancedImageTarget("other", "Other", bytes, geometry = geometry)),
            detectorFactory = { detector }, ensureSessionUsable = { fixture.checkpoint() })
        fixture.capabilities.initialize()
        return fixture
    }

    private class Fixture(val source: Bitmap) {
        lateinit var capabilities: ScreenProofCapabilities
        var active: Bitmap? = null
        var captures = 0
        var pins = 0
        var releases = 0
        var failSearch = false
        var failPin = false
        var failAtSearch: Int? = null
        var beforeRead: () -> Unit = {}
        var beforeGeometry: () -> Unit = {}
        // Host tests use a controlled engine oracle; native probes cover actual rotation pixels.
        var rotationSize: (Int, Int, Double) -> Point = { width, height, _ -> Point(height + 1, width + 1) }
        var checkpoint: () -> Unit = {}
        val copies = mutableListOf<Bitmap>()
        val results = ArrayDeque<List<DetectionResult>>()
        val matchingOptions = mutableListOf<Pair<Double, Double?>>()
        val methods = mutableListOf<Pair<ImageMatchMethod, Boolean>>()
        val masks = mutableListOf<ImageMatchMask?>()
        val thresholds = mutableListOf<Double>()
        val rotations = mutableListOf<Double>()
        val geometryCalls = mutableListOf<Triple<Int, Int, Double>>()
        val templateSizes = mutableListOf<Point>()
        val observed = mutableListOf<Int>()
        suspend fun execute(operation: String, args: JSONObject) = JSONObject(capabilities.execute(operation, args.toString()))
        suspend fun close() { capabilities.close(); source.recycle() }
    }
}
