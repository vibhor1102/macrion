/*
 * Copyright (C) 2025 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.common.actions.gesture

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Point
import io.github.vibhor1102.macrion.core.base.gesture.MAX_TOUCH_DURATION_MS
import io.github.vibhor1102.macrion.core.base.extensions.nextIntInOffset
import io.github.vibhor1102.macrion.core.base.extensions.nextLongInOffset
import io.github.vibhor1102.macrion.core.base.extensions.safeLineTo
import io.github.vibhor1102.macrion.core.base.extensions.safeMoveTo
import io.github.vibhor1102.macrion.core.base.gesture.SwipePath
import io.github.vibhor1102.macrion.core.common.actions.utils.RANDOMIZATION_DURATION_MAX_OFFSET_MS
import io.github.vibhor1102.macrion.core.common.actions.utils.RANDOMIZATION_POSITION_MAX_OFFSET_PX
import kotlin.random.Random

/** Randomize a curved swipe as one shape, rather than distorting each of its nodes. */
fun SwipePath.toGesturePath(random: Random?): Path {
    if (random == null) return toAndroidPath()
    val allPoints = nodes.flatMap { listOfNotNull(it.position, it.controlIn, it.controlOut) }
    val offsetX = random.nextInt(-RANDOMIZATION_POSITION_MAX_OFFSET_PX, RANDOMIZATION_POSITION_MAX_OFFSET_PX + 1)
        .toFloat().coerceAtLeast(-allPoints.minOf { it.x })
    val offsetY = random.nextInt(-RANDOMIZATION_POSITION_MAX_OFFSET_PX, RANDOMIZATION_POSITION_MAX_OFFSET_PX + 1)
        .toFloat().coerceAtLeast(-allPoints.minOf { it.y })
    return toAndroidPath(offsetX, offsetY)
}


fun Path.moveTo(position: Point, random: Random?) {
    if (random == null) safeMoveTo(position.x, position.y)
    else safeMoveTo(
        random.nextIntInOffset(position.x, RANDOMIZATION_POSITION_MAX_OFFSET_PX),
        random.nextIntInOffset(position.y, RANDOMIZATION_POSITION_MAX_OFFSET_PX),
    )
}

fun Path.line(from: Point?, to: Point?, random: Random?) {
    if (from == null || to == null) return

    moveTo(from, random)
    lineTo(to, random)
}

private fun Path.lineTo(position: Point, random: Random?) {
    if (random == null) safeLineTo(position.x, position.y)
    else safeLineTo(
        random.nextIntInOffset(position.x, RANDOMIZATION_POSITION_MAX_OFFSET_PX),
        random.nextIntInOffset(position.y, RANDOMIZATION_POSITION_MAX_OFFSET_PX),
    )
}

private fun GestureDescription.Builder.addTimedStroke(
    path: Path,
    durationMs: Long,
    startTime: Long = 0,
    random: Random?,
): GestureDescription.StrokeDescription {
    val actualDurationMs = random
        ?.nextLongInOffset(durationMs, RANDOMIZATION_DURATION_MAX_OFFSET_MS)
        ?: durationMs

    try {
        val normalizedStart = startTime.toNormalizedStrokeStartTime()
        val stroke = GestureDescription.StrokeDescription(
            path,
            normalizedStart,
            actualDurationMs.coerceIn(1L, MAX_TOUCH_DURATION_MS - normalizedStart),
        )
        addStroke(stroke)
        return stroke
    } catch (ex: IllegalStateException) {
        throw IllegalStateException("Invalid gesture; Duration=$durationMs", ex)
    } catch (ex: IllegalArgumentException) {
        throw IllegalArgumentException("Invalid gesture; Duration=$durationMs", ex)
    }
}

/** The delay remaining after Android finishes dispatching the combined gesture. */
data class CombinedGesture(val description: GestureDescription, val tailDelayMs: Long)

class CombinedGestureBuilder(private val random: Random?) {
    private data class StrokeTiming(val endTimeMs: Long, val waitAfterMs: Long)

    private val builder = GestureDescription.Builder()
    private val timings = mutableListOf<StrokeTiming>()

    fun addStroke(path: Path, durationMs: Long, waitBeforeMs: Long?, waitAfterMs: Long?) {
        val stroke = builder.addTimedStroke(path, durationMs, waitBeforeMs ?: 0L, random)
        timings.add(StrokeTiming(stroke.startTime + stroke.duration, waitAfterMs ?: 0L))
    }

    fun addClickStroke(position: Point, durationMs: Long, waitBeforeMs: Long?, waitAfterMs: Long?) {
        addStroke(clickGesturePath(position, random), durationMs, waitBeforeMs, waitAfterMs)
    }

    fun addSwipeStroke(
        from: Point,
        to: Point,
        swipePath: SwipePath?,
        durationMs: Long,
        waitBeforeMs: Long?,
        waitAfterMs: Long?,
    ) {
        addStroke(swipeGesturePath(from, to, swipePath, random), durationMs, waitBeforeMs, waitAfterMs)
    }

    fun build(): CombinedGesture {
        val description = builder.build()
        val gestureEnd = timings.maxOf { it.endTimeMs }
        // Each wait starts when its own finger lifts, while other fingers may still be down.
        val tailDelay = timings.maxOf { it.waitAfterMs - (gestureEnd - it.endTimeMs) }.coerceAtLeast(0L)
        return CombinedGesture(description, tailDelay)
    }
}

fun buildClickGesture(position: Point, durationMs: Long, random: Random? = null): GestureDescription =
    GestureDescription.Builder().buildSingleStroke(
        path = clickGesturePath(position, random),
        durationMs = durationMs,
        random = random,
    )

fun buildSwipeGesture(
    from: Point,
    to: Point,
    swipePath: SwipePath? = null,
    durationMs: Long,
    random: Random? = null,
): GestureDescription =
    GestureDescription.Builder().buildSingleStroke(
        path = swipeGesturePath(from, to, swipePath, random),
        durationMs = durationMs,
        random = random,
    )

private fun clickGesturePath(position: Point, random: Random?): Path =
    Path().apply { moveTo(position, random) }

private fun swipeGesturePath(from: Point, to: Point, swipePath: SwipePath?, random: Random?): Path =
    swipePath?.toGesturePath(random) ?: Path().apply { line(from, to, random) }

fun GestureDescription.Builder.buildSingleStroke(
    path: Path,
    durationMs: Long,
    startTime: Long = 0,
    random: Random?,
): GestureDescription {
    addTimedStroke(path, durationMs, startTime, random)
    return build()
}

private fun Long.toNormalizedStrokeStartTime(): Long =
    coerceIn(0, MAX_TOUCH_DURATION_MS - 1)
