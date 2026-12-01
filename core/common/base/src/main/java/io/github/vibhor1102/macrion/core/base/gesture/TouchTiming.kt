package io.github.vibhor1102.macrion.core.base.gesture

/** Android dispatches at most ten strokes within a one-minute gesture. */
const val MAX_TOUCH_STROKES = 10
const val MAX_TOUCH_DURATION_MS = 59_999L

/** Standalone waits run outside the Android gesture and do not share its duration limit. */
fun isTouchTimingValid(duration: Long?, before: Long?, after: Long?): Boolean =
    duration != null && duration in 1..MAX_TOUCH_DURATION_MS &&
        (before ?: 0L) >= 0L && (after ?: 0L) >= 0L

/** A child's wait-before is its stroke start offset inside the combined gesture. */
fun isCombinedTouchTimingValid(duration: Long?, before: Long?, after: Long?): Boolean =
    combinedStrokeEndTime(duration, before) != null && (after ?: 0L) >= 0L

/** End of a stroke on the Android gesture timeline, if both duration and start offset fit. */
fun combinedStrokeEndTime(duration: Long?, before: Long?): Long? {
    if (duration == null || duration !in 1..MAX_TOUCH_DURATION_MS) return null
    val start = before ?: 0L
    if (start !in 0..(MAX_TOUCH_DURATION_MS - duration)) return null
    return start + duration
}

/** Each wait-after starts when its own finger lifts, including while other fingers remain down. */
fun combinedTouchTailDelay(endTimes: List<Long>, waitsAfter: List<Long>): Long {
    val gestureEnd = endTimes.maxOrNull() ?: return 0L
    return endTimes.indices.maxOfOrNull { index ->
        ((waitsAfter.getOrNull(index) ?: 0L) - (gestureEnd - endTimes[index])).coerceAtLeast(0L)
    } ?: 0L
}
