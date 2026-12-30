/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.gesture

import android.graphics.Path
import android.os.Build
import io.github.vibhor1102.macrion.core.base.gesture.MAX_TOUCH_DURATION_MS
import io.github.vibhor1102.macrion.core.base.gesture.MAX_TOUCH_STROKES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class GestureBurstCompilerTest {

    @Test fun packsSequentialClicksSwipesAndPausesIntoSingleBoundedGesture() {
        val compiler = GestureBurstCompiler()
        assertTrue(compiler.tryAddStrokeGroup(listOf(BurstStroke(tap(10f, 20f), durationMs = 20L)), waitBeforeMs = 15L, waitAfterMs = 10L))
        assertTrue(compiler.tryAddPause(30L))
        assertTrue(compiler.tryAddStrokeGroup(listOf(BurstStroke(swipe(0f, 0f, 100f, 100f), durationMs = 50L)), waitBeforeMs = 5L, waitAfterMs = 25L))
        assertTrue(compiler.tryAddPause(40L))

        val burst = compiler.flush()
        assertNotNull(burst)
        burst!!
        assertEquals(15L, burst.leadingDelayMs)
        assertEquals(2, burst.strokeCount)
        assertEquals(4, burst.actionCount)
        assertEquals(2, burst.description.strokeCount)

        val s0 = burst.description.getStroke(0)
        val s1 = burst.description.getStroke(1)
        assertEquals(0L, s0.startTime)
        assertEquals(20L, s0.duration)
        // 20 (stroke0) + 10 (waitAfter0) + 30 (pause) + 5 (waitBefore1) = 65
        assertEquals(65L, s1.startTime)
        assertEquals(50L, s1.duration)
        assertEquals(115L, burst.totalGestureDurationMs)
        // 25 (waitAfter1) + 40 (trailing pause) = 65
        assertEquals(65L, burst.tailDelayMs)
        assertTrue(compiler.isEmpty)
        assertNull(compiler.flush())
    }

    @Test fun splitsAtMaxStrokeCapAndPreservesTimeline() {
        val compiler = GestureBurstCompiler()
        val bursts = mutableListOf<CompiledGestureBurst>()
        for (i in 0 until 25) {
            val stroke = listOf(BurstStroke(tap(i.toFloat(), 10f), durationMs = 20L))
            if (!compiler.tryAddStrokeGroup(stroke, waitAfterMs = 10L)) {
                bursts.add(compiler.flush()!!)
                assertTrue(compiler.tryAddStrokeGroup(stroke, waitAfterMs = 10L))
            }
        }
        bursts.add(compiler.flush()!!)

        assertEquals(3, bursts.size)
        assertEquals(listOf(10, 10, 5), bursts.map { it.strokeCount })
        assertTrue(bursts.all { it.strokeCount <= MAX_TOUCH_STROKES })
        bursts.forEach { burst ->
            for (i in 1 until burst.description.strokeCount) {
                val prev = burst.description.getStroke(i - 1)
                val curr = burst.description.getStroke(i)
                assertTrue("Expected sequential strokes", curr.startTime >= prev.startTime + prev.duration)
            }
        }
    }

    @Test fun splitsAtMaxDurationCapWithoutDroppingTrailingWait() {
        val compiler = GestureBurstCompiler(
            maxInBurstPauseMs = 1_000L,
            maxBurstHorizonMs = MAX_TOUCH_DURATION_MS,
        )
        assertTrue(compiler.tryAddStrokeGroup(listOf(BurstStroke(tap(1f, 1f), durationMs = 40_000L)), waitAfterMs = 50L))
        assertTrue(compiler.tryAddPause(100L))
        // 40_150 + 20_000 = 60_150 > 59_999 -> must reject and keep prior burst intact.
        assertFalse(compiler.tryAddStrokeGroup(listOf(BurstStroke(tap(2f, 2f), durationMs = 20_000L))))

        val first = compiler.flush()!!
        assertEquals(1, first.strokeCount)
        assertEquals(2, first.actionCount)
        assertEquals(40_000L, first.totalGestureDurationMs)
        assertEquals(150L, first.tailDelayMs)

        assertTrue(compiler.tryAddStrokeGroup(listOf(BurstStroke(tap(2f, 2f), durationMs = 20_000L))))
        val second = compiler.flush()!!
        assertEquals(1, second.strokeCount)
        assertEquals(20_000L, second.totalGestureDurationMs)
    }

    @Test fun preservesInternalSplitActionConcurrencyWhileSequentialAcrossGroups() {
        val compiler = GestureBurstCompiler()
        assertTrue(compiler.tryAddStrokeGroup(listOf(BurstStroke(tap(5f, 5f), durationMs = 50L)), waitAfterMs = 20L))

        val splitStrokes = listOf(
            BurstStroke(tap(100f, 100f), durationMs = 100L, startOffsetMs = 0L, waitAfterMs = 300L),
            BurstStroke(swipe(200f, 200f, 300f, 300f), durationMs = 200L, startOffsetMs = 50L, waitAfterMs = 0L),
        )
        assertTrue(compiler.tryAddStrokeGroup(splitStrokes, waitBeforeMs = 10L, waitAfterMs = 15L))

        val burst = compiler.flush()!!
        assertEquals(3, burst.strokeCount)
        assertEquals(2, burst.actionCount)
        // Stroke 0: 0..50
        assertEquals(0L, burst.description.getStroke(0).startTime)
        assertEquals(50L, burst.description.getStroke(0).duration)
        // Split group starts at 50 + 20 + 10 = 80
        // Sub 0: 80..180 (waitAfter 300 -> tail at 480)
        assertEquals(80L, burst.description.getStroke(1).startTime)
        assertEquals(100L, burst.description.getStroke(1).duration)
        // Sub 1: 130..330 (overlaps sub 0 intentionally, preserving concurrency!)
        assertEquals(130L, burst.description.getStroke(2).startTime)
        assertEquals(200L, burst.description.getStroke(2).duration)
        // gestureEnd = 330, cursor = max(480, 330) + 15 = 495 -> tail = 165
        assertEquals(330L, burst.totalGestureDurationMs)
        assertEquals(165L, burst.tailDelayMs)
    }

    @Test fun enforcesResponsiveDefaultBurstHorizonAndFallsBackForLongActions() {
        val compiler = GestureBurstCompiler()
        assertEquals(GestureBurstCompiler.DEFAULT_MAX_BURST_HORIZON_MS, compiler.maxBurstHorizonMs)

        // Single action longer than 400 ms horizon must be rejected so caller falls back to baseline.
        assertFalse(compiler.tryAddStrokeGroup(listOf(BurstStroke(swipe(0f, 0f, 100f, 100f), durationMs = 600L))))
        assertTrue(compiler.isEmpty)

        // Slower taps (50 ms press + 50 ms gap = 100 ms/tap): 4 taps end at 350 ms <= 400 ms;
        // 5th tap would end at 450 ms > 400 ms so it must flush into a new burst.
        val bursts = mutableListOf<CompiledGestureBurst>()
        for (i in 0 until 10) {
            val stroke = listOf(BurstStroke(tap(i.toFloat(), 20f), durationMs = 50L))
            if (!compiler.tryAddStrokeGroup(stroke, waitAfterMs = 50L)) {
                bursts.add(compiler.flush()!!)
                assertTrue(compiler.tryAddStrokeGroup(stroke, waitAfterMs = 50L))
            }
        }
        bursts.add(compiler.flush()!!)

        assertEquals(listOf(4, 4, 2), bursts.map { it.strokeCount })
        assertTrue(bursts.all { it.totalGestureDurationMs <= compiler.maxBurstHorizonMs })
    }

    @Test fun rejectsLongInterActionPauseAndLongTrailingGapForInterruptibility() {
        val compiler = GestureBurstCompiler(maxInBurstPauseMs = 200L, maxBurstHorizonMs = 400L)
        assertTrue(compiler.tryAddStrokeGroup(listOf(BurstStroke(tap(1f, 1f), durationMs = 20L))))
        assertFalse(compiler.tryAddPause(201L))
        assertEquals(1, compiler.pendingStrokeCount)
        compiler.flush()

        assertTrue(compiler.tryAddStrokeGroup(listOf(BurstStroke(tap(1f, 1f), durationMs = 20L)), waitAfterMs = 250L))
        assertFalse(compiler.tryAddStrokeGroup(listOf(BurstStroke(tap(2f, 2f), durationMs = 20L))))
        val first = compiler.flush()!!
        assertEquals(250L, first.tailDelayMs)
    }

    @Test fun rejectsLeadingPauseAndInvalidGroupsWithoutMutatingState() {
        val compiler = GestureBurstCompiler()
        assertFalse(compiler.tryAddPause(100L))
        assertFalse(compiler.tryAddStrokeGroup(emptyList()))
        assertFalse(compiler.tryAddStrokeGroup(listOf(BurstStroke(tap(0f, 0f), durationMs = 0L))))
        assertFalse(compiler.tryAddStrokeGroup(listOf(BurstStroke(tap(0f, 0f), durationMs = MAX_TOUCH_DURATION_MS + 1L))))
        assertFalse(compiler.tryAddStrokeGroup(List(MAX_TOUCH_STROKES + 1) { BurstStroke(tap(0f, 0f), durationMs = 10L) }))
        assertTrue(compiler.isEmpty)
    }

    private fun tap(x: Float, y: Float): Path = Path().apply { moveTo(x, y) }
    private fun swipe(x0: Float, y0: Float, x1: Float, y1: Float): Path =
        Path().apply { moveTo(x0, y0); lineTo(x1, y1) }
}
