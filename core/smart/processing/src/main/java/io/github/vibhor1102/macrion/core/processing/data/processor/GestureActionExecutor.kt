/*
 * Copyright (C) 2024 Kevin Buzeau
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.core.processing.data.processor

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Point
import android.util.Log
import io.github.vibhor1102.macrion.core.common.actions.gesture.CombinedGestureBuilder
import io.github.vibhor1102.macrion.core.common.actions.gesture.buildSingleStroke
import io.github.vibhor1102.macrion.core.common.actions.gesture.line
import io.github.vibhor1102.macrion.core.common.actions.gesture.moveTo
import io.github.vibhor1102.macrion.core.common.actions.gesture.toGesturePath
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import kotlinx.coroutines.delay
import kotlin.random.Random

/** Builds Smart gestures from saved coordinates, live counters, and condition matches. */
internal class GestureActionExecutor(
    private val random: Random?,
    private val readCounter: (String) -> Double?,
    private val dispatchGesture: suspend (GestureDescription, Boolean) -> Boolean,
) {
    suspend fun executeClick(event: Event, click: Click, results: ConditionsResults?): Boolean {
        val path = clickPath(event, click, results) ?: return true

        click.waitBeforeMs?.takeIf { it > 0 }?.let { delay(it) }

        val clickGesture = GestureDescription.Builder().buildSingleStroke(
            path = path,
            durationMs = click.pressDuration!!,
            random = random,
        )

        if (!dispatchGesture(clickGesture, click.requiresCurrentFrame())) return false

        click.waitAfterMs?.takeIf { it > 0 }?.let { delay(it) }
        return true
    }

    private fun clickPath(event: Event, click: Click, results: ConditionsResults?): Path? =
        when (click.positionType) {
            Click.PositionType.USER_SELECTED ->
                resolvePosition(click.position, click.positionCounters, readCounter)?.let { position ->
                    Path().apply { moveTo(position, random) }
                }
            Click.PositionType.ON_DETECTED_CONDITION ->
                detectedConditionClickPath(event, click, results)
        }

    private fun detectedConditionClickPath(event: Event, click: Click, results: ConditionsResults?): Path? {
        if (event !is ScreenEvent) return null

        val result = when {
            event.conditionOperator == OR -> results?.getFirstScreenConditionDetectedResult()
            else -> click.clickOnConditionId?.let { results?.getScreenConditionResult(it) }
        }

        if (result == null) {
            Log.w(TAG, "Click is invalid, can't execute")
            return null
        }

        if (!result.haveBeenDetected || !result.isFulfilled) return null
        val center = result.position ?: return null
        val offset = resolvePosition(
            fixed = click.clickOffset ?: Point(0, 0),
            counters = click.positionCounters,
            readCounter = readCounter,
            allowNegative = true,
        ) ?: return null
        val x = center.x.toLong() + offset.x
        val y = center.y.toLong() + offset.y
        if (x !in 0..Int.MAX_VALUE.toLong() || y !in 0..Int.MAX_VALUE.toLong()) return null
        return Path().apply { moveTo(Point(x.toInt(), y.toInt()), random) }
    }

    suspend fun executeSwipe(swipe: Swipe): Boolean {
        val from = resolvePosition(swipe.from, swipe.fromCounters, readCounter) ?: return true
        val to = resolvePosition(swipe.to, swipe.toCounters, readCounter) ?: return true

        swipe.waitBeforeMs?.takeIf { it > 0 }?.let { delay(it) }

        val swipeGesture = GestureDescription.Builder().buildSingleStroke(
            path = swipePath(swipe, from, to),
            durationMs = swipe.swipeDuration!!,
            random = random,
        )

        if (!dispatchGesture(swipeGesture, swipe.requiresCurrentFrame())) return false

        swipe.waitAfterMs?.takeIf { it > 0 }?.let { delay(it) }
        return true
    }

    /** Resolve every stroke before dispatching the combined gesture. */
    suspend fun executeSplitAction(event: Event, splitAction: SplitAction, results: ConditionsResults?): Boolean {
        if (!splitAction.isComplete()) return true

        val builder = CombinedGestureBuilder(random)
        var requiresCurrentFrame = false
        for (subAction in splitAction.subActions) {
            when (subAction) {
                is Swipe -> {
                    val from = resolvePosition(subAction.from, subAction.fromCounters, readCounter)
                        ?: return true
                    val to = resolvePosition(subAction.to, subAction.toCounters, readCounter)
                        ?: return true
                    val path = swipePath(subAction, from, to)
                    builder.addStroke(path, subAction.swipeDuration!!, subAction.waitBeforeMs, subAction.waitAfterMs)
                    requiresCurrentFrame = requiresCurrentFrame || subAction.requiresCurrentFrame()
                }
                is Click -> {
                    val path = clickPath(event, subAction, results) ?: return true
                    builder.addStroke(path, subAction.pressDuration!!, subAction.waitBeforeMs, subAction.waitAfterMs)
                    requiresCurrentFrame = requiresCurrentFrame || subAction.requiresCurrentFrame()
                }
                else -> Unit
            }
        }

        val gesture = builder.build()
        if (!dispatchGesture(gesture.description, requiresCurrentFrame)) return false
        if (gesture.tailDelayMs > 0L) delay(gesture.tailDelayMs)
        return true
    }

    private fun Click.requiresCurrentFrame(): Boolean =
        positionType == Click.PositionType.ON_DETECTED_CONDITION || positionCounters != null

    private fun Swipe.requiresCurrentFrame(): Boolean = fromCounters != null || toCounters != null

    private fun swipePath(swipe: Swipe, from: Point, to: Point): Path =
        swipe.path?.toGesturePath(random) ?: Path().apply { line(from, to, random) }
}

private const val TAG = "GestureActionExecutor"
