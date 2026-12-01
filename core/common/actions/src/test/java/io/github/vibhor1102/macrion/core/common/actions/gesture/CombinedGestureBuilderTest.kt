package io.github.vibhor1102.macrion.core.common.actions.gesture

import android.graphics.Path
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class CombinedGestureBuilderTest {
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
