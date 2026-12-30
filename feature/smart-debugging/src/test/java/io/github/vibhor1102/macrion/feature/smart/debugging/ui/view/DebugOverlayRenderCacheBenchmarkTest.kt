/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.view

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.View
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.conditiontry.computeOcrReadoutScreenRect
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.OcrCandidateUiState
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.ScreenConditionResultUiState
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class DebugOverlayRenderCacheBenchmarkTest {

    @Test
    fun ocrCandidateLabelCacheReusesIdenticalEntriesAndInvalidatesOnStyleOrMeasurerChange() {
        val stats = DebugOverlayCacheStats()
        val cache = OcrCandidateLabelCache(maxEntries = 3, stats = stats)
        val measurerA = mockk<TextMeasurer>()
        val measurerB = mockk<TextMeasurer>()
        val styleA = TextStyle(fontSize = 11.sp)
        val styleB = TextStyle(fontSize = 13.sp)
        val resultA = mockk<TextLayoutResult>()
        val resultB = mockk<TextLayoutResult>()

        every { measurerA.measure(any<String>(), styleA, any(), any(), any(), any<Constraints>()) } returns resultA
        every { measurerA.measure(any<String>(), styleB, any(), any(), any(), any<Constraints>()) } returns resultB
        every { measurerB.measure(any<String>(), styleA, any(), any(), any(), any<Constraints>()) } returns resultB

        val first = cache.getOrMeasure(measurerA, "Claim", 0.944, styleA, 240)
        // Rounds to same 94% -> cache hit!
        val second = cache.getOrMeasure(measurerA, "Claim", 0.941, styleA, 240)
        assertSame(first, second)
        assertEquals(1L, stats.labelMeasureCalls)
        assertEquals(1L, stats.labelCacheHits)

        // Style change invalidates cache.
        val styleChanged = cache.getOrMeasure(measurerA, "Claim", 0.944, styleB, 240)
        assertSame(resultB, styleChanged)
        assertEquals(2L, stats.labelMeasureCalls)
        assertEquals(1, cache.size())

        // Measurer change invalidates cache.
        val measurerChanged = cache.getOrMeasure(measurerB, "Claim", 0.944, styleA, 240)
        assertSame(resultB, measurerChanged)
        assertEquals(3L, stats.labelMeasureCalls)

        // Bounded LRU eviction holds at maxEntries = 3.
        cache.getOrMeasure(measurerB, "One", 0.90, styleA, 240)
        cache.getOrMeasure(measurerB, "Two", 0.91, styleA, 240)
        cache.getOrMeasure(measurerB, "Three", 0.92, styleA, 240)
        assertEquals(3, cache.size())
    }

    @Test
    fun zeroAllocScreenRectTrackerMatchesBaselineAndSkipsUnchangedFrames() {
        val context: Context = RuntimeEnvironment.getApplication()
        var hostX = 100
        var hostY = 200
        val hostView = object : View(context) {
            override fun getLocationOnScreen(outLocation: IntArray) {
                outLocation[0] = hostX
                outLocation[1] = hostY
            }
        }
        val stats = DebugOverlayCacheStats()
        val tracker = ZeroAllocScreenRectTracker(stats)
        val emitted = mutableListOf<Rect?>()

        val bounds = ComposeRect(10f, 20f, 110f, 56f)
        val expected = computeOcrReadoutScreenRect(hostView, bounds)

        repeat(50) {
            tracker.updateIfChanged(hostView, bounds) { emitted.add(it) }
        }
        assertEquals(1, emitted.size)
        assertEquals(expected, emitted.single())
        assertEquals(1L, stats.preDrawRectUpdates)
        assertEquals(49L, stats.preDrawRectSkips)

        // Move host view -> emits updated rect once.
        hostX = 140
        tracker.updateIfChanged(hostView, bounds) { emitted.add(it) }
        tracker.updateIfChanged(hostView, bounds) { emitted.add(it) }
        assertEquals(2, emitted.size)
        assertEquals(computeOcrReadoutScreenRect(hostView, bounds), emitted.last())

        // Null clears once.
        tracker.updateIfChanged(hostView, null) { emitted.add(it) }
        tracker.updateIfChanged(hostView, null) { emitted.add(it) }
        assertEquals(3, emitted.size)
        assertNull(emitted.last())
    }

    @Test
    fun benchmark300LiveOcrDebugFramesBaselineVsCached() {
        val stats = DebugOverlayCacheStats()
        val cache = OcrCandidateLabelCache(maxEntries = 64, stats = stats)
        val style = DebugOverlayView.CandidateLabelTextStyle
        var baselineMeasures = 0L
        val layoutStub = mockk<TextLayoutResult>()

        val measurer = mockk<TextMeasurer>()
        every { measurer.measure(any<String>(), style, any(), any(), any(), any<Constraints>()) } answers {
            // Simulate non-trivial shaping work (~20 µs equivalent deterministic loop? No, just count calls cleanly).
            layoutStub
        }

        val candidates = (0 until 10).map { i ->
            OcrCandidateUiState(
                bounds = Rect(40, 200 + i * 48, 360, 240 + i * 48),
                text = "Menu Item $i",
                recognitionConfidence = 0.90 + (i % 5) * 0.01,
                matchScore = 0.0,
            )
        }
        val frameResults = List(300) { frame ->
            // Every 30 frames (once per second), one candidate's confidence fluctuates by 1%.
            val updated = candidates.mapIndexed { idx, candidate ->
                if (idx == 0 && (frame / 30) % 2 == 1) {
                    candidate.copy(recognitionConfidence = 0.91)
                } else candidate
            }
            ScreenConditionResultUiState(
                positive = false,
                coordinates = Rect(),
                confidenceRate = 0.0,
                isOcrCondition = true,
                searchArea = Rect(20, 180, 900, 740),
                ocrCandidates = updated,
            )
        }

        // Baseline: measure all 10 candidates on every frame.
        val baselineMappedStart = System.nanoTime()
        var lastBaseline: List<DebugOverlayView.DisplayedResult> = emptyList()
        for (result in frameResults) {
            val mapped = DebugOverlayView.mapResultsForDisplay(listOf(result))
            lastBaseline = mapped
            for (candidate in mapped.single().ocrCandidates) {
                val confPct = (candidate.recognitionConfidence * 100.0).toInt().coerceIn(0, 100)
                measurer.measure(
                    text = "\"${candidate.text}\" · $confPct%",
                    style = style,
                    maxLines = 1,
                    constraints = Constraints(maxWidth = 600),
                )
                baselineMeasures++
            }
        }
        val baselineNs = System.nanoTime() - baselineMappedStart

        // Cached: structural equality skip + LRU label cache.
        val cachedMappedStart = System.nanoTime()
        var lastCached: List<DebugOverlayView.DisplayedResult> = emptyList()
        var cachedSkips = 0L
        var cachedApplies = 0L
        for (result in frameResults) {
            val mapped = DebugOverlayView.mapResultsForDisplay(listOf(result))
            if (mapped == lastCached) {
                cachedSkips++
                continue
            }
            lastCached = mapped
            cachedApplies++
            for (candidate in mapped.single().ocrCandidates) {
                cache.getOrMeasure(
                    textMeasurer = measurer,
                    text = candidate.text,
                    recognitionConfidence = candidate.recognitionConfidence,
                    style = style,
                    maxTextWidthPx = 600,
                )
            }
        }
        val cachedNs = System.nanoTime() - cachedMappedStart

        assertEquals(lastBaseline, lastCached)
        assertEquals(3_000L, baselineMeasures)
        assertEquals(10L, cachedApplies)
        assertEquals(290L, cachedSkips)
        assertEquals(11L, stats.labelMeasureCalls)
        assertTrue("Expected >100x fewer measure calls", baselineMeasures > stats.labelMeasureCalls * 100L)

        println(
            "DebugOverlayRenderCache BENCHMARK (300 live OCR frames, 10 candidates): " +
                "baselineMeasures=$baselineMeasures, cachedMeasures=${stats.labelMeasureCalls} " +
                "(${baselineMeasures / stats.labelMeasureCalls}x fewer), " +
                "labelCacheHits=${stats.labelCacheHits}, " +
                "redrawsApplied=$cachedApplies/300, redrawsSkipped=$cachedSkips/300, " +
                "baselineHostUs=${baselineNs / 1000}, cachedHostUs=${cachedNs / 1000}",
        )
    }
}
