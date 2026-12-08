package io.github.vibhor1102.macrion.core.common.actions.gesture

import android.graphics.Path
import android.graphics.Point
import android.os.Build
import io.github.vibhor1102.macrion.core.base.gesture.SwipePath
import io.github.vibhor1102.macrion.core.base.gesture.SwipePoint
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class CombinedGestureBuilderTest {
    @Test fun buildClickAndSwipeGesturesPreserveTimingWithoutRandomization() {
        val click = buildClickGesture(Point(40, 80), durationMs = 25L, random = null)
        assertEquals(1, click.strokeCount)
        assertEquals(0L, click.getStroke(0).startTime)
        assertEquals(25L, click.getStroke(0).duration)

        val lineSwipe = buildSwipeGesture(Point(10, 20), Point(100, 200), swipePath = null, durationMs = 300L, random = null)
        assertEquals(1, lineSwipe.strokeCount)
        assertEquals(0L, lineSwipe.getStroke(0).startTime)
        assertEquals(300L, lineSwipe.getStroke(0).duration)

        val curvedPath = SwipePath.line(SwipePoint(10f, 20f), SwipePoint(100f, 200f))
        val curvedSwipe = buildSwipeGesture(Point(10, 20), Point(100, 200), swipePath = curvedPath, durationMs = 450L, random = null)
        assertEquals(1, curvedSwipe.strokeCount)
        assertEquals(0L, curvedSwipe.getStroke(0).startTime)
        assertEquals(450L, curvedSwipe.getStroke(0).duration)
    }

    @Test fun addClickAndSwipeStrokesComputeStartAndTailDelay() {
        val gesture = CombinedGestureBuilder(random = null).apply {
            addClickStroke(Point(50, 60), durationMs = 100L, waitBeforeMs = 0L, waitAfterMs = 900L)
            addSwipeStroke(Point(100, 100), Point(200, 200), swipePath = null, durationMs = 500L, waitBeforeMs = 200L, waitAfterMs = 100L)
        }.build()

        assertEquals(2, gesture.description.strokeCount)
        assertEquals(0L, gesture.description.getStroke(0).startTime)
        assertEquals(100L, gesture.description.getStroke(0).duration)
        assertEquals(200L, gesture.description.getStroke(1).startTime)
        assertEquals(500L, gesture.description.getStroke(1).duration)
        // First finger lifts at 100ms with 900ms waitAfter (until 1000ms); second lifts at 700ms with 100ms waitAfter (until 800ms).
        assertEquals(300L, gesture.tailDelayMs)
    }
    @Test fun waitStartsWhenItsOwnFingerLifts() {
        fun tailDelay(earlyWait: Long, lateWait: Long?): Long =
            CombinedGestureBuilder(random = null).apply {
                // Add the later stroke first to make sure waits follow strokes regardless of order.
                addStroke(tapPath(), durationMs = 800, waitBeforeMs = 200, waitAfterMs = lateWait)
                addStroke(tapPath(), durationMs = 100, waitBeforeMs = null, waitAfterMs = earlyWait)
            }.build().tailDelayMs

        assertEquals(0L, tailDelay(500, null))
        assertEquals(300L, tailDelay(1200, null))
        assertEquals(500L, tailDelay(1200, 500))
    }

    @Test fun tailDelayUsesTheRandomizedDurationClampedToTheGestureLimit() {
        val random = object : Random() {
            override fun nextBits(bitCount: Int): Int = error("Expected a bounded duration draw")
            override fun nextLong(from: Long, until: Long): Long = until - 1
        }
        val gesture = CombinedGestureBuilder(random).apply {
            addStroke(tapPath(), durationMs = 100, waitBeforeMs = null, waitAfterMs = 60_000)
            addStroke(tapPath(), durationMs = 2, waitBeforeMs = 59_996, waitAfterMs = null)
        }.build()

        assertEquals(105L, gesture.description.getStroke(0).duration)
        assertEquals(3L, gesture.description.getStroke(1).duration)
        assertEquals(106L, gesture.tailDelayMs)
    }

    private fun tapPath(): Path = Path().apply { moveTo(10f, 10f) }
}
