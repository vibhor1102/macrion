package io.github.vibhor1102.macrion.core.base.gesture

import org.junit.Assert.*
import org.junit.Test

class TouchTimingTest {
    @Test fun invalidOffsetsDurationsAndOverflowAreRejected() {
        assertTrue(isTouchTimingValid(100, 120_000, 180_000))
        assertTrue(isCombinedTouchTimingValid(100, 59_899, 180_000))
        assertFalse(isTouchTimingValid(100, -1, null))
        assertFalse(isTouchTimingValid(100, null, -1))
        assertFalse(isCombinedTouchTimingValid(100, -1, null))
        assertFalse(isCombinedTouchTimingValid(100, Long.MAX_VALUE, null))
        assertFalse(isCombinedTouchTimingValid(0, null, null))
        assertFalse(isCombinedTouchTimingValid(100, 59900, null))
        assertTrue(isCombinedTouchTimingValid(100, 59899, 500))
    }
}
