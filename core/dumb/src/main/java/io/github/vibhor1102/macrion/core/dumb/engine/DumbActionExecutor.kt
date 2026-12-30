/*
 * Copyright (C) 2023 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.dumb.engine

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.util.Log

import io.github.vibhor1102.macrion.core.base.workarounds.UnblockGestureScheduler
import io.github.vibhor1102.macrion.core.base.workarounds.buildUnblockGesture
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.common.actions.gesture.BurstStroke
import io.github.vibhor1102.macrion.core.common.actions.gesture.CombinedGestureBuilder
import io.github.vibhor1102.macrion.core.common.actions.gesture.GestureBurstCompiler
import io.github.vibhor1102.macrion.core.common.actions.gesture.GestureRetryPolicy
import io.github.vibhor1102.macrion.core.common.actions.gesture.buildSingleStroke
import io.github.vibhor1102.macrion.core.common.actions.gesture.line
import io.github.vibhor1102.macrion.core.common.actions.gesture.moveTo
import io.github.vibhor1102.macrion.core.common.actions.gesture.toGesturePath
import io.github.vibhor1102.macrion.core.common.actions.utils.getPauseDurationMs
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.domain.model.Repeatable

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

@Singleton
class DumbActionExecutor @Inject constructor(
    private val androidExecutor: AndroidActionExecutor,
) {

    @Volatile private var unblockGestureScheduler: UnblockGestureScheduler? = null
    @Volatile private var burstCompilationEnabled: Boolean = false

    fun setUnblockWorkaround(isEnabled: Boolean) {
        unblockGestureScheduler = if (isEnabled) UnblockGestureScheduler() else null
    }

    fun setBurstCompilationEnabled(isEnabled: Boolean) {
        burstCompilationEnabled = isEnabled
    }

    suspend fun onScenarioLoopFinished() {
        if (unblockGestureScheduler?.shouldTrigger() == true) {
            withContext(Dispatchers.Main) {
                Log.i(TAG, "Injecting unblock gesture")
                androidExecutor.dispatchGesture(
                    GestureDescription.Builder().buildUnblockGesture()
                )
            }
        }
    }

    suspend fun executeDumbActions(actions: List<DumbAction>, randomize: Boolean) {
        currentCoroutineContext().ensureActive()
        if (!burstCompilationEnabled || randomize) {
            actions.forEach { action -> executeDumbAction(action, randomize) }
            return
        }

        val compiler = GestureBurstCompiler()

        suspend fun flushBurst() {
            val burst = compiler.flush() ?: return
            if (burst.leadingDelayMs > 0L) delay(burst.leadingDelayMs)
            withContext(Dispatchers.Main) {
                if (burst.strokeCount > 1) {
                    androidExecutor.dispatchGestureWithPolicy(burst.description, GestureRetryPolicy.NO_RETRY_AFTER_ACCEPT)
                } else {
                    androidExecutor.dispatchGesture(burst.description)
                }
            }
            if (burst.tailDelayMs > 0L) delay(burst.tailDelayMs)
        }

        suspend fun addGroupOrFlush(
            strokes: List<BurstStroke>,
            waitBeforeMs: Long,
            waitAfterMs: Long,
        ): Boolean {
            if (compiler.tryAddStrokeGroup(strokes, waitBeforeMs, waitAfterMs)) return true
            if (compiler.isEmpty) return false
            flushBurst()
            return compiler.tryAddStrokeGroup(strokes, waitBeforeMs, waitAfterMs)
        }

        for (action in actions) {
            currentCoroutineContext().ensureActive()
            when (action) {
                is DumbAction.DumbPause -> {
                    if (!compiler.tryAddPause(action.pauseDurationMs)) {
                        flushBurst()
                        delay(action.pauseDurationMs)
                    }
                }
                is DumbAction.DumbClick -> {
                    if (action.isRepeatInfinite || action.repeatCount <= 0) {
                        flushBurst()
                        executeDumbClick(action, random = null)
                        continue
                    }
                    val before = action.waitBeforeMs ?: 0L
                    val after = action.waitAfterMs ?: 0L
                    for (iteration in 0 until action.repeatCount) {
                        currentCoroutineContext().ensureActive()
                        val path = Path().apply { moveTo(action.position, random = null) }
                        val stroke = BurstStroke(path = path, durationMs = action.pressDurationMs)
                        val iterBefore = if (iteration == 0) before else 0L
                        val iterAfter = action.repeatDelayMs + (if (iteration == action.repeatCount - 1) after else 0L)
                        if (!addGroupOrFlush(listOf(stroke), iterBefore, iterAfter)) {
                            flushBurst()
                            if (iterBefore > 0L) delay(iterBefore)
                            val single = GestureDescription.Builder().buildSingleStroke(
                                path = Path().apply { moveTo(action.position, random = null) },
                                durationMs = action.pressDurationMs,
                                random = null,
                            )
                            withContext(Dispatchers.Main) { androidExecutor.dispatchGesture(single) }
                            if (iterAfter > 0L) delay(iterAfter)
                        }
                    }
                }
                is DumbAction.DumbSwipe -> {
                    if (action.isRepeatInfinite || action.repeatCount <= 0) {
                        flushBurst()
                        executeDumbSwipe(action, random = null)
                        continue
                    }
                    val before = action.waitBeforeMs ?: 0L
                    val after = action.waitAfterMs ?: 0L
                    for (iteration in 0 until action.repeatCount) {
                        currentCoroutineContext().ensureActive()
                        val path = action.path?.toGesturePath(random = null) ?: Path().apply {
                            line(from = action.fromPosition, to = action.toPosition, random = null)
                        }
                        val stroke = BurstStroke(path = path, durationMs = action.swipeDurationMs)
                        val iterBefore = if (iteration == 0) before else 0L
                        val iterAfter = action.repeatDelayMs + (if (iteration == action.repeatCount - 1) after else 0L)
                        if (!addGroupOrFlush(listOf(stroke), iterBefore, iterAfter)) {
                            flushBurst()
                            if (iterBefore > 0L) delay(iterBefore)
                            val single = GestureDescription.Builder().buildSingleStroke(
                                path = path,
                                durationMs = action.swipeDurationMs,
                                random = null,
                            )
                            withContext(Dispatchers.Main) { androidExecutor.dispatchGesture(single) }
                            if (iterAfter > 0L) delay(iterAfter)
                        }
                    }
                }
                is DumbAction.DumbSplitAction -> {
                    if (!action.isValid()) continue
                    if (action.isRepeatInfinite || action.repeatCount <= 0) {
                        flushBurst()
                        executeDumbSplitAction(action, random = null)
                        continue
                    }
                    val parentBefore = action.waitBeforeMs ?: 0L
                    val parentAfter = action.waitAfterMs ?: 0L
                    val strokes = action.toBurstStrokes()
                    if (strokes == null) {
                        flushBurst()
                        executeDumbSplitAction(action, random = null)
                        continue
                    }
                    for (iteration in 0 until action.repeatCount) {
                        currentCoroutineContext().ensureActive()
                        val iterBefore = if (iteration == 0) parentBefore else 0L
                        val iterAfter = action.repeatDelayMs + (if (iteration == action.repeatCount - 1) parentAfter else 0L)
                        if (!addGroupOrFlush(strokes, iterBefore, iterAfter)) {
                            flushBurst()
                            if (iterBefore > 0L) delay(iterBefore)
                            executeDumbSplitAction(
                                action.copy(
                                    repeatCount = 1,
                                    isRepeatInfinite = false,
                                    repeatDelayMs = 0L,
                                    waitBeforeMs = null,
                                    waitAfterMs = null,
                                ),
                                random = null,
                            )
                            if (iterAfter > 0L) delay(iterAfter)
                        }
                    }
                }
            }
        }
        flushBurst()
    }

    private fun DumbAction.DumbSplitAction.toBurstStrokes(): List<BurstStroke>? {
        val strokes = ArrayList<BurstStroke>(subActions.size)
        for (sub in subActions) {
            when (sub) {
                is DumbAction.DumbClick -> strokes.add(
                    BurstStroke(
                        path = Path().apply { moveTo(sub.position, random = null) },
                        durationMs = sub.pressDurationMs,
                        startOffsetMs = sub.waitBeforeMs ?: 0L,
                        waitAfterMs = sub.waitAfterMs ?: 0L,
                    )
                )
                is DumbAction.DumbSwipe -> strokes.add(
                    BurstStroke(
                        path = sub.path?.toGesturePath(random = null) ?: Path().apply {
                            line(from = sub.fromPosition, to = sub.toPosition, random = null)
                        },
                        durationMs = sub.swipeDurationMs,
                        startOffsetMs = sub.waitBeforeMs ?: 0L,
                        waitAfterMs = sub.waitAfterMs ?: 0L,
                    )
                )
                else -> return null
            }
        }
        return strokes
    }

    suspend fun executeDumbAction(action: DumbAction, randomize: Boolean) {
        currentCoroutineContext().ensureActive()
        val random = Random.Default.takeIf { randomize }
        when (action) {
            is DumbAction.DumbClick -> executeDumbClick(action, random)
            is DumbAction.DumbSwipe -> executeDumbSwipe(action, random)
            is DumbAction.DumbPause -> delay(action.pauseDurationMs.getPauseDurationMs(random))
            is DumbAction.DumbSplitAction -> executeDumbSplitAction(action, random)
        }
    }

    private suspend fun executeDumbClick(dumbClick: DumbAction.DumbClick, random: Random?) {
        dumbClick.waitBeforeMs?.takeIf { it > 0 }?.let { delay(it) }
        val clickGesture = GestureDescription.Builder().buildSingleStroke(
            path = Path().apply { moveTo(dumbClick.position, random) },
            durationMs = dumbClick.pressDurationMs,
            random = random,
        )

        executeRepeatableGesture(clickGesture, dumbClick)
        dumbClick.waitAfterMs?.takeIf { it > 0 }?.let { delay(it) }
    }

    private suspend fun executeDumbSwipe(dumbSwipe: DumbAction.DumbSwipe, random: Random?) {
        dumbSwipe.waitBeforeMs?.takeIf { it > 0 }?.let { delay(it) }
        val swipeGesture = GestureDescription.Builder().buildSingleStroke(
            path = dumbSwipe.path?.toGesturePath(random) ?: Path().apply {
                line(from = dumbSwipe.fromPosition, to = dumbSwipe.toPosition, random = random)
            },
            durationMs = dumbSwipe.swipeDurationMs,
            random = random,
        )

        executeRepeatableGesture(swipeGesture, dumbSwipe)
        dumbSwipe.waitAfterMs?.takeIf { it > 0 }?.let { delay(it) }
    }

    private suspend fun executeDumbSplitAction(splitAction: DumbAction.DumbSplitAction, random: Random?) {
        if (!splitAction.isValid()) return
        splitAction.waitBeforeMs?.takeIf { it > 0 }?.let { delay(it) }
        val builder = CombinedGestureBuilder(random)
        for (sub in splitAction.subActions) {
            when (sub) {
                is DumbAction.DumbClick -> {
                    val path = Path().apply { moveTo(sub.position, random) }
                    builder.addStroke(path, sub.pressDurationMs, sub.waitBeforeMs, sub.waitAfterMs)
                }
                is DumbAction.DumbSwipe -> {
                    val path = Path().apply {
                        addPath(sub.path?.toGesturePath(random) ?: Path().apply {
                            line(from = sub.fromPosition, to = sub.toPosition, random = random)
                        })
                    }
                    builder.addStroke(path, sub.swipeDurationMs, sub.waitBeforeMs, sub.waitAfterMs)
                }
                else -> Unit
            }
        }

        val gesture = builder.build()
        executeRepeatableGesture(gesture.description, splitAction, gesture.tailDelayMs)
        splitAction.waitAfterMs?.takeIf { it > 0 }?.let { delay(it) }
    }

    private suspend fun executeRepeatableGesture(gesture: GestureDescription, repeatable: Repeatable, tailDelay: Long = 0L) {
        repeatable.repeat {
            withContext(Dispatchers.Main) {
                androidExecutor.dispatchGesture(gesture)
            }
            if (tailDelay > 0L) delay(tailDelay)
        }
    }
}

private const val TAG = "DumbActionExecutor"
