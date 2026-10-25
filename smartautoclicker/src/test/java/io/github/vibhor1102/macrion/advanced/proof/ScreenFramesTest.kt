/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.display.config.DisplayInfo
import io.github.vibhor1102.macrion.core.display.config.DisplayInsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenFramesTest {
    private val first = "1".repeat(32)
    private val second = "2".repeat(32)

    @Test fun `screen dimensions require a usable session but no capture`() = runTest {
        val fixture = fixture()
        try {
            val info = fixture.execute("screen_info", JSONObject())
            assertEquals(2, info.getInt("width"))
            assertEquals(2, info.getInt("height"))
            assertEquals(0, fixture.captures)
            expectFailure<IllegalArgumentException> { fixture.execute("screen_info", JSONObject().put("extra", true)) }
            fixture.usable = false
            expectFailure<IllegalStateException> { fixture.execute("screen_info", JSONObject()) }
            assertEquals(0, fixture.captures)
        } finally { fixture.close() }
    }

    @Test fun `display details preserve provider metadata without acquiring screen pixels`() = runTest {
        var info = DisplayInfo(2, 2, 90, 420, DisplayInsets(1, 0, 0, 0))
        val fixture = fixture { info }
        try {
            val details = fixture.execute("screen_details", JSONObject())
            assertEquals(2, details.getInt("width"))
            assertEquals(2, details.getInt("height"))
            assertEquals(90, details.getInt("rotation"))
            assertEquals(420, details.getInt("densityDpi"))
            assertEquals(1, details.getJSONObject("cutoutInsets").getInt("left"))
            assertEquals(0, fixture.captures)
            expectFailure<IllegalArgumentException> { fixture.execute("screen_details", JSONObject().put("extra", true)) }
            info = info.copy(widthPx = 3)
            expectFailure<IllegalStateException> { fixture.execute("screen_details", JSONObject()) }
            info = info.copy(widthPx = 2)
            fixture.usable = false
            expectFailure<IllegalStateException> { fixture.execute("screen_details", JSONObject()) }
            assertEquals(0, fixture.captures)
        } finally { fixture.close() }
    }

    @Test fun `a legacy provider reports missing details explicitly rather than inventing zero values`() = runTest {
        val fixture = fixture()
        try {
            val details = fixture.execute("screen_details", JSONObject())
            assertEquals(5, details.length())
            assertTrue(details.isNull("rotation"))
            assertTrue(details.isNull("densityDpi"))
            assertTrue(details.isNull("cutoutInsets"))
            assertEquals(0, fixture.captures)
        } finally { fixture.close() }
    }

    @Test fun `invalidation while display metadata is collected prevents publication`() = runTest {
        var invalidate = {}
        val fixture = fixture {
            invalidate()
            DisplayInfo(2, 2, 0, 420, null)
        }
        invalidate = { fixture.usable = false }
        try {
            expectFailure<IllegalStateException> { fixture.execute("screen_details", JSONObject()) }
            assertEquals(0, fixture.captures)
        } finally { fixture.close() }
    }

    @Test fun `retained pixels survive recorder reuse and another capture without reacquiring`() = runTest {
        val fixture = fixture()
        try {
            val metadata = fixture.execute("capture_frame", frame(first))
            fixture.source.eraseColor(Color.BLUE)
            fixture.execute("capture_frame", frame(second))
            assertEquals(2, metadata.getInt("width"))
            assertEquals(2, metadata.getInt("height"))
            assertEquals(first, metadata.getString("frame"))
            assertEquals(0xFF0000, fixture.pixel(first))
            assertEquals(0x0000FF, fixture.pixel(second))
            assertEquals(2, fixture.captures)

            fixture.execute("release_frame", frame(first))
            fixture.execute("release_frame", frame(first))
            expectFailure<IllegalArgumentException> { fixture.pixel(first) }
            assertEquals(0x0000FF, fixture.pixel(second))
            assertFalse(fixture.source.isRecycled)
        } finally { fixture.close() }
    }

    @Test fun `malformed capture and pixel requests never recapture or reinterpret indices`() = runTest {
        val fixture = fixture()
        try {
            for (args in listOf(frame("invalid"), frame(first).put("extra", true), JSONObject().put("frame", 1))) {
                expectFailure<RuntimeException> { fixture.execute("capture_frame", args) }
            }
            assertEquals(0, fixture.captures)
            fixture.execute("capture_frame", frame(first))
            val invalidPoints = listOf(
                JSONArray(), JSONArray().put(JSONArray().put(0)),
                JSONArray().put(JSONArray().put(true).put(0)),
                JSONArray().put(JSONArray().put(0.5).put(0)),
                JSONArray().put(JSONArray().put(-1).put(0)),
                JSONArray().put(JSONArray().put(2).put(0)),
                JSONArray().put(JSONArray().put(Long.MAX_VALUE).put(0)),
                JSONArray().put(JSONArray().put(0).put(2)),
            )
            for (points in invalidPoints) {
                expectFailure<IllegalArgumentException> {
                    fixture.execute("frame_pixels", frame(first).put("points", points))
                }
            }
            expectFailure<IllegalArgumentException> { fixture.pixel(second) }
            assertEquals(0xFF0000, fixture.pixel(first))
            assertEquals(1, fixture.captures)
        } finally { fixture.close() }
    }

    @Test fun `cancellation after copy releases the unpublished frame`() = runTest {
        val fixture = fixture()
        try {
            // Entry checkpoint, post-acquisition checkpoint, then post-copy checkpoint.
            fixture.failAtCheckpoint = fixture.checkpoints + 3
            expectFailure<CancellationException> { fixture.execute("capture_frame", frame(first)) }
            assertTrue(fixture.copies.single().isRecycled)
            fixture.failAtCheckpoint = -1
            // The same ID can be retained again only if the cancelled copy was removed.
            fixture.execute("capture_frame", frame(first))
            assertEquals(0xFF0000, fixture.pixel(first))
        } finally { fixture.close() }
    }

    @Test fun `cancellation before admission and geometry mismatch recycle unowned snapshots`() = runTest {
        val fixture = fixture()
        try {
            fixture.failAtCheckpoint = fixture.checkpoints + 2
            expectFailure<CancellationException> { fixture.execute("capture_frame", frame(first)) }
            assertTrue(fixture.copies.last().isRecycled)
            fixture.failAtCheckpoint = -1
            fixture.wrongGeometry = true
            expectFailure<IllegalStateException> { fixture.execute("capture_frame", frame(first)) }
            assertTrue(fixture.copies.last().isRecycled)
            fixture.wrongGeometry = false
            fixture.execute("capture_frame", frame(first))
            assertFalse(fixture.copies.last().isRecycled)
            assertEquals(0xFF0000, fixture.pixel(first))
            fixture.execute("release_frame", frame(first))
            assertTrue(fixture.copies.all { it.isRecycled })
            assertFalse(fixture.source.isRecycled)
        } finally { fixture.close() }
    }

    @Test fun `frame limits and duplicate IDs reject before another recorder copy`() = runTest {
        val fixture = fixture()
        val ids = (1..8).map { it.toString().repeat(32) }
        val overflow = "9".repeat(32)
        try {
            ids.forEach { fixture.execute("capture_frame", frame(it)) }
            assertEquals(8, fixture.captures)
            expectFailure<IllegalStateException> { fixture.execute("capture_frame", frame(overflow)) }
            expectFailure<IllegalArgumentException> { fixture.execute("capture_frame", frame(ids.first())) }
            assertEquals(8, fixture.captures)
            assertEquals(8, fixture.copies.size)
            fixture.execute("release_frame", frame(ids.first()))
            assertTrue(fixture.copies.first().isRecycled)
            fixture.execute("capture_frame", frame(overflow))
            assertEquals(9, fixture.captures)
            assertEquals(0xFF0000, fixture.pixel(overflow))
            fixture.capabilities.close()
            assertTrue(fixture.copies.all { it.isRecycled })
        } finally { fixture.close() }
    }

    @Test fun `release remains possible after session invalidation and teardown rejects reads`() = runTest {
        val fixture = fixture()
        try {
            fixture.execute("capture_frame", frame(first))
            fixture.usable = false
            assertTrue(fixture.execute("release_frame", frame(first)).getBoolean("released"))
            expectFailure<IllegalStateException> { fixture.pixel(first) }
            fixture.capabilities.close()
            fixture.usable = true
            expectFailure<IllegalStateException> { fixture.pixel(first) }
            fixture.execute("release_frame", frame(first))
        } finally { fixture.close() }
    }

    @Test fun `frame adoption transfers ownership only on successful admission`() {
        val owned = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val rejected = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val frames = RetainedScreenFrames(maxPixels = 4, maxFrames = 2)
        try {
            frames.checkCapacity(first, 2, 2)
            frames.adopt(first, owned)
            assertSame(owned, frames.get(first))
            expectFailureSync<IllegalStateException> { frames.checkCapacity(second, 2, 2) }
            expectFailureSync<IllegalStateException> { frames.adopt(second, rejected) }
            expectFailureSync<IllegalArgumentException> { frames.adopt(first, rejected) }
            assertFalse(rejected.isRecycled)
            frames.release(first)
            assertTrue(owned.isRecycled)
            frames.adopt(second, rejected)
            frames.close()
            assertTrue(rejected.isRecycled)
            expectFailureSync<IllegalStateException> { frames.get(second) }
        } finally {
            frames.close()
            if (!owned.isRecycled) owned.recycle()
            if (!rejected.isRecycled) rejected.recycle()
        }
    }

    private fun frame(id: String) = JSONObject().put("frame", id)

    private suspend fun TestScope.fixture(displayInfoProvider: (suspend () -> DisplayInfo)? = null): Fixture {
        val fixture = Fixture(Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) })
        val recorder = mock<DisplayRecorder>()
        whenever(recorder.acquireLatestBitmapCopy()).thenAnswer {
            fixture.captures++
            (if (fixture.wrongGeometry) Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888)
                else checkNotNull(fixture.source.copy(Bitmap.Config.ARGB_8888, false))).also { fixture.copies.add(it) }
        }
        fixture.capabilities = ScreenProofCapabilities(
            recorder, mock<AndroidActionExecutor>(), UnconfinedTestDispatcher(testScheduler),
            null, null, Rect(0, 0, 2, 2), Point(2, 2), ownedImageTargets = emptyList(),
            detectorFactory = { mock<ImageDetector>() },
            displayInfoProvider = displayInfoProvider,
            ensureSessionUsable = {
                check(fixture.usable) { "Session invalidated" }
                fixture.checkpoints++
                if (fixture.checkpoints == fixture.failAtCheckpoint) throw CancellationException("Cancelled after copy")
            },
        )
        fixture.capabilities.initialize()
        return fixture
    }

    private class Fixture(val source: Bitmap) {
        lateinit var capabilities: ScreenProofCapabilities
        var captures = 0
        var checkpoints = 0
        var failAtCheckpoint = -1
        var usable = true
        var wrongGeometry = false
        val copies = mutableListOf<Bitmap>()
        suspend fun execute(operation: String, args: JSONObject) = JSONObject(capabilities.execute(operation, args.toString()))
        suspend fun pixel(id: String) = execute("frame_pixels", JSONObject().put("frame", id)
            .put("points", JSONArray().put(JSONArray().put(0).put(0)))).getJSONArray("colors").getInt(0)
        suspend fun close() { capabilities.close(); source.recycle() }
    }

    private suspend inline fun <reified T : Throwable> expectFailure(block: suspend () -> Unit) {
        try { block(); fail("Expected ${T::class.simpleName}") }
        catch (error: Throwable) { if (error !is T) throw error }
    }

    private inline fun <reified T : Throwable> expectFailureSync(block: () -> Unit) {
        try { block(); fail("Expected ${T::class.simpleName}") }
        catch (error: Throwable) { if (error !is T) throw error }
    }
}
