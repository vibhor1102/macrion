/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.gesture

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import io.github.vibhor1102.macrion.core.base.gesture.MAX_TOUCH_DURATION_MS
import io.github.vibhor1102.macrion.core.base.gesture.MAX_TOUCH_STROKES

/**
 * Deterministic stroke input for [GestureBurstCompiler].
 *
 * All [startOffsetMs] values inside a group are relative to the group's start cursor.
 * Groups with multiple strokes preserve their internal multistroke concurrency (e.g. SplitAction),
 * while consecutive groups are placed strictly sequentially on the gesture timeline.
 */
data class BurstStroke(
    val path: Path,
    val durationMs: Long,
    val startOffsetMs: Long = 0L,
    val waitAfterMs: Long = 0L,
)

/**
 * A compiled gesture burst backed by [CombinedGestureBuilder].
 *
 * @param leadingDelayMs delay to execute via coroutine before submitting [description].
 * @param description Android [GestureDescription] containing 1..maxStrokes strokes.
 * @param tailDelayMs remaining delay after [description] finishes (stroke waitAfter / trailing pauses).
 * @param actionCount number of logical actions (including absorbed pauses) represented in this burst.
 * @param strokeCount number of strokes packed into [description].
 * @param totalGestureDurationMs end time of the last stroke inside [description].
 */
data class CompiledGestureBurst(
    val leadingDelayMs: Long,
    val description: GestureDescription,
    val tailDelayMs: Long,
    val actionCount: Int,
    val strokeCount: Int,
    val totalGestureDurationMs: Long,
)

/**
 * Compiles contiguous deterministic Click/Swipe/Pause/SplitAction sequences into bounded
 * multi-stroke [GestureDescription] batches using [CombinedGestureBuilder].
 *
 * Safety invariants:
 * - Strictly preserves sequential ordering between consecutive stroke groups
 *   (`nextGroup.startTime >= previousGroup.maxStrokeEndTime`).
 * - Preserves multistroke concurrency only within explicitly grouped strokes (e.g. SplitAction).
 * - Never exceeds [maxStrokes] (capped at [MAX_TOUCH_STROKES] = 10), [maxDurationMs]
 *   (capped at [MAX_TOUCH_DURATION_MS] = 59,999 ms), or the responsive real-time burst horizon
 *   [maxBurstHorizonMs] (default [DEFAULT_MAX_BURST_HORIZON_MS] = 400 ms). Longer single actions
 *   fall back to the exact baseline dispatch path instead of entering a burst.
 * - Keeps inter-action pauses longer than [maxInBurstPauseMs] outside the gesture timeline so
 *   long idle waits remain immediately interruptible by user touches or Stop commands.
 * - Keeps leading waits on the first stroke group in [CompiledGestureBurst.leadingDelayMs] to
 *   maximize the gesture timeline budget and preserve pre-dispatch interruptibility.
 */
class GestureBurstCompiler(
    maxStrokes: Int = MAX_TOUCH_STROKES,
    maxDurationMs: Long = MAX_TOUCH_DURATION_MS,
    maxInBurstPauseMs: Long = DEFAULT_MAX_IN_BURST_PAUSE_MS,
    maxBurstHorizonMs: Long = DEFAULT_MAX_BURST_HORIZON_MS,
) {
    val maxStrokes: Int = maxStrokes.coerceIn(1, MAX_TOUCH_STROKES)
    val maxDurationMs: Long = maxDurationMs.coerceIn(1L, MAX_TOUCH_DURATION_MS)
    val maxBurstHorizonMs: Long = maxBurstHorizonMs.coerceIn(1L, this.maxDurationMs)
    val maxInBurstPauseMs: Long = maxInBurstPauseMs.coerceIn(0L, this.maxBurstHorizonMs)

    /** Effective gesture end-time cap enforcing both platform limits and the responsive horizon. */
    private val effectiveMaxDurationMs: Long = minOf(this.maxDurationMs, this.maxBurstHorizonMs)

    private var builder: CombinedGestureBuilder? = null
    private var leadingDelayMs: Long = 0L
    private var cursorMs: Long = 0L
    private var maxStrokeEndMs: Long = 0L
    private var strokeCount: Int = 0
    private var actionCount: Int = 0

    val isEmpty: Boolean get() = strokeCount == 0
    val pendingStrokeCount: Int get() = strokeCount
    val pendingActionCount: Int get() = actionCount

    /**
     * Attempts to absorb a deterministic pause into the currently open burst.
     *
     * Returns false (leaving state unchanged) if there is no open burst, the pause exceeds
     * [maxInBurstPauseMs], the pause is negative, or absorbing it would exceed [maxDurationMs].
     */
    fun tryAddPause(pauseDurationMs: Long): Boolean {
        if (isEmpty || pauseDurationMs < 0L) return false
        if (pauseDurationMs == 0L) {
            actionCount++
            return true
        }
        if (pauseDurationMs > maxInBurstPauseMs) return false
        if (pauseDurationMs > effectiveMaxDurationMs - cursorMs) return false
        cursorMs += pauseDurationMs
        actionCount++
        return true
    }

    /**
     * Attempts to append one logical action's strokes (1 stroke for Click/Swipe, N for SplitAction)
     * into the current burst.
     *
     * Returns false (leaving state unchanged) if the group is empty/invalid, exceeds [maxStrokes],
     * would exceed the burst stroke cap, has an inter-action [waitBeforeMs] longer than
     * [maxInBurstPauseMs], or would push any stroke end past [maxDurationMs].
     */
    fun tryAddStrokeGroup(
        strokes: List<BurstStroke>,
        waitBeforeMs: Long = 0L,
        waitAfterMs: Long = 0L,
    ): Boolean {
        if (strokes.isEmpty() || waitBeforeMs < 0L || waitAfterMs < 0L) return false
        if (strokes.size > maxStrokes || strokeCount + strokes.size > maxStrokes) return false

        val isFirstGroup = isEmpty
        val groupStartMs: Long = if (isFirstGroup) {
            0L
        } else {
            val existingGapMs = (cursorMs - maxStrokeEndMs).coerceAtLeast(0L)
            if (existingGapMs > maxInBurstPauseMs || waitBeforeMs > maxInBurstPauseMs - existingGapMs) return false
            if (waitBeforeMs > effectiveMaxDurationMs - cursorMs) return false
            cursorMs + waitBeforeMs
        }

        var groupMaxStrokeEndMs = maxStrokeEndMs
        var groupMaxTailEndMs = groupStartMs
        for (stroke in strokes) {
            if (stroke.durationMs !in 1L..effectiveMaxDurationMs) return false
            if (stroke.startOffsetMs < 0L || stroke.waitAfterMs < 0L) return false
            if (stroke.startOffsetMs > effectiveMaxDurationMs - groupStartMs) return false
            val absStartMs = groupStartMs + stroke.startOffsetMs
            if (stroke.durationMs > effectiveMaxDurationMs - absStartMs) return false
            val absEndMs = absStartMs + stroke.durationMs
            if (absEndMs > groupMaxStrokeEndMs) groupMaxStrokeEndMs = absEndMs
            val strokeTailEnd = if (stroke.waitAfterMs > Long.MAX_VALUE - absEndMs) {
                Long.MAX_VALUE
            } else {
                absEndMs + stroke.waitAfterMs
            }
            if (strokeTailEnd > groupMaxTailEndMs) groupMaxTailEndMs = strokeTailEnd
        }

        val nextCursorMs = if (waitAfterMs > Long.MAX_VALUE - groupMaxTailEndMs) {
            Long.MAX_VALUE
        } else {
            groupMaxTailEndMs + waitAfterMs
        }

        val activeBuilder = builder ?: CombinedGestureBuilder(random = null).also { builder = it }
        if (isFirstGroup) {
            leadingDelayMs = waitBeforeMs
        }
        for (stroke in strokes) {
            activeBuilder.addStroke(
                path = stroke.path,
                durationMs = stroke.durationMs,
                waitBeforeMs = groupStartMs + stroke.startOffsetMs,
                waitAfterMs = stroke.waitAfterMs,
            )
        }
        cursorMs = nextCursorMs
        maxStrokeEndMs = groupMaxStrokeEndMs
        strokeCount += strokes.size
        actionCount += 1
        return true
    }

    /** Finalizes and returns the pending burst, or null if empty. Resets the compiler state. */
    fun flush(): CompiledGestureBurst? {
        val activeBuilder = builder ?: return null
        if (strokeCount == 0) {
            reset()
            return null
        }
        val combined = activeBuilder.build()
        val trailingCursorWaitMs = (cursorMs - maxStrokeEndMs).coerceAtLeast(0L)
        val result = CompiledGestureBurst(
            leadingDelayMs = leadingDelayMs,
            description = combined.description,
            tailDelayMs = maxOf(combined.tailDelayMs, trailingCursorWaitMs),
            actionCount = actionCount,
            strokeCount = strokeCount,
            totalGestureDurationMs = maxStrokeEndMs,
        )
        reset()
        return result
    }

    /** Discards any pending un-flushed burst state. */
    fun reset() {
        builder = null
        leadingDelayMs = 0L
        cursorMs = 0L
        maxStrokeEndMs = 0L
        strokeCount = 0
        actionCount = 0
    }

    companion object {
        /**
         * Maximum real-time horizon packed into a single burst gesture (target: 250–500 ms).
         * Keeps physical pause/cancel/toolbar interruption responsive; longer actions fall back to baseline.
         */
        const val DEFAULT_MAX_BURST_HORIZON_MS: Long = 400L

        /**
         * Maximum inter-action pause fused inside a single [GestureDescription].
         * Longer pauses stay outside Android's in-flight gesture for immediate touch/Stop responsiveness.
         */
        const val DEFAULT_MAX_IN_BURST_PAUSE_MS: Long = 250L
    }
}
