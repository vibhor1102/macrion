/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.gesture

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import io.github.vibhor1102.macrion.core.base.gesture.SwipePoint
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.hypot
import kotlin.math.roundToLong

/** All coordinates are actual pixels. Speed is 720-short-edge pixels per 12 ms. */
data class TouchWaypoint(val position: SwipePoint, val holdMs: Long = 0, val speed: Double = 20.0)

data class TimedSwipeLeg(val from: SwipePoint, val to: SwipePoint)
data class TimedSwipeStep(val durationMs: Long, val fingers: List<TimedSwipeLeg>)
class TimedSwipePlan internal constructor(val steps: List<TimedSwipeStep>, val durationMs: Long)

private data class Segment(val begin: Long, val end: Long, val from: SwipePoint, val to: SwipePoint)

/** Split only at waypoint arrival/hold boundaries; all fingers share each dispatch interval. */
fun planTimedSwipe(paths: List<List<TouchWaypoint>>, referenceScale: Double): TimedSwipePlan {
    require(paths.size in 1..GestureDescription.getMaxStrokeCount()) { "Invalid finger count" }
    require(referenceScale.isFinite() && referenceScale > 0) { "Invalid gesture reference scale" }
    require(paths.all { it.size in 2..256 } && paths.sumOf { it.size } <= 1024) { "Invalid waypoint count" }
    val schedules = paths.map { path ->
        val segments = mutableListOf<Segment>()
        var elapsed = 0L
        fun append(from: SwipePoint, to: SwipePoint, duration: Long) {
            require(duration >= 0 && duration <= 60_000 - elapsed) { "Waypoint gesture exceeds sixty seconds" }
            if (duration > 0) {
                segments.add(Segment(elapsed, elapsed + duration, from, to))
                elapsed += duration
            }
        }
        path.forEachIndexed { index, point ->
            require(point.position.x.isFinite() && point.position.y.isFinite() && point.position.x >= 0 && point.position.y >= 0)
            require(point.holdMs in 0..60_000 && point.speed.isFinite() && point.speed > 0)
            append(point.position, point.position, point.holdMs)
            if (index < path.lastIndex) {
                val next = path[index + 1].position
                val distance = hypot(next.x.toDouble() - point.position.x, next.y.toDouble() - point.position.y)
                require(distance.isFinite()) { "Invalid swipe distance" }
                if (distance > 0) {
                    val duration = distance / referenceScale / point.speed * 12
                    require(duration.isFinite() && duration <= 60_000 - elapsed) { "Waypoint gesture exceeds sixty seconds" }
                    append(point.position, next, duration.roundToLong().coerceAtLeast(1))
                }
            }
        }
        if (segments.isEmpty()) append(path.last().position, path.last().position, 1)
        segments.toList()
    }
    val duration = schedules.maxOf { it.last().end }
    val boundaries = (listOf(0L, duration) + schedules.flatMap { schedule -> schedule.map { it.end } }).distinct().sorted()
    fun position(schedule: List<Segment>, time: Long): SwipePoint {
        val segment = schedule.firstOrNull { time < it.end } ?: return schedule.last().to
        val progress = (time - segment.begin).toDouble() / (segment.end - segment.begin)
        return SwipePoint((segment.from.x + (segment.to.x.toDouble() - segment.from.x) * progress).toFloat(),
            (segment.from.y + (segment.to.y.toDouble() - segment.from.y) * progress).toFloat())
    }
    val steps = boundaries.zipWithNext().map { (from, to) ->
        TimedSwipeStep(to - from, schedules.map { TimedSwipeLeg(position(it, from), position(it, to)) })
    }
    return TimedSwipePlan(steps, duration)
}

/** Caller owns the physical gesture lane until this returns, including release after cancellation. */
suspend fun dispatchTimedSwipe(
    plan: TimedSwipePlan,
    dispatch: suspend (GestureDescription) -> Boolean,
    checkpoint: () -> Unit,
    releaseFailed: () -> Unit,
) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
        throw UnsupportedOperationException("Waypoint holds require Android 8 or newer; recorded gestures remain available")
    }
    val context = currentCoroutineContext()
    var held = emptyList<GestureDescription.StrokeDescription>()
    var lastPositions = emptyList<SwipePoint>()
    var primary: Throwable? = null
    try {
        plan.steps.forEachIndexed { index, step ->
            context.ensureActive()
            checkpoint()
            val continues = index < plan.steps.lastIndex
            val strokes = step.fingers.mapIndexed { finger, leg ->
                val path = Path().apply {
                    moveTo(leg.from.x, leg.from.y)
                    if (leg.to != leg.from) lineTo(leg.to.x, leg.to.y)
                }
                if (held.isEmpty()) GestureDescription.StrokeDescription(path, 0, step.durationMs, continues)
                else held[finger].continueStroke(path, 0, step.durationMs, continues)
            }
            val gesture = GestureDescription.Builder().apply { strokes.forEach { addStroke(it) } }.build()
            val completed = withContext(NonCancellable) {
                context.ensureActive()
                checkpoint()
                // An unconfirmed dispatch might still leave a continued pointer
                // down. Conservatively attempt its release on error/timeout too.
                if (continues) {
                    held = strokes
                    lastPositions = step.fingers.map { it.to }
                }
                dispatch(gesture).also { success ->
                    if (success) {
                        // Retain ownership inside this non-cancellable block: a
                        // cancellation on return must still release held fingers.
                        held = if (continues) strokes else emptyList()
                        lastPositions = step.fingers.map { it.to }
                    }
                }
            }
            check(completed) { "Android did not complete a waypoint gesture segment" }
            context.ensureActive()
            checkpoint()
        }
    } catch (failure: Throwable) {
        primary = failure
        throw failure
    } finally {
        if (held.isNotEmpty()) {
            val released = try {
                withContext(NonCancellable) {
                    val gesture = GestureDescription.Builder().apply {
                        held.forEachIndexed { index, stroke ->
                            val point = lastPositions[index]
                            addStroke(stroke.continueStroke(Path().apply { moveTo(point.x, point.y) }, 0, 1, false))
                        }
                    }.build()
                    dispatch(gesture)
                }
            } catch (_: Exception) { false }
            if (!released) {
                releaseFailed()
                val failure = IllegalStateException("Could not confirm release of continued touches; reload the macro before more input")
                primary?.addSuppressed(failure) ?: throw failure
            }
        }
    }
}
