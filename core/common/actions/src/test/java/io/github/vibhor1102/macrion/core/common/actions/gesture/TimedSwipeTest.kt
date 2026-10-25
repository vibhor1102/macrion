/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions.gesture

import android.accessibilityservice.GestureDescription
import io.github.vibhor1102.macrion.core.base.gesture.SwipePoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TimedSwipeTest {
    private fun point(x: Float, hold: Long = 0, speed: Double = 20.0) = TouchWaypoint(SwipePoint(x, 10f), hold, speed)
    private fun path() = listOf(point(10f, 80), point(30f, 70, 10.0), point(50f, 100))

    @Test fun `initial intermediate and final holds stay separate from outgoing travel speed`() {
        val plan = planTimedSwipe(listOf(path()), 1.0)
        assertEquals(listOf(80L, 12L, 70L, 24L, 100L), plan.steps.map { it.durationMs })
        assertEquals(286L, plan.durationMs)
        assertEquals(listOf(10f, 30f, 30f, 50f, 50f), plan.steps.map { it.fingers.single().to.x })
        val scaled = path().map { it.copy(position = SwipePoint(it.position.x * 2, it.position.y * 2)) }
        assertEquals(plan.durationMs, planTimedSwipe(listOf(scaled), 2.0).durationMs)
    }

    @Test fun `fingers preserve independent schedules and shorter paths remain held until shared release`() = runTest {
        val shorter = listOf(point(100f, 20), point(120f, 30, 10.0))
        val plan = planTimedSwipe(listOf(path(), shorter), 1.0)
        val dispatched = mutableListOf<GestureDescription>()
        dispatchTimedSwipe(plan, { dispatched.add(it); true }, {}, { fail("Unexpected release failure") })
        assertEquals(plan.steps.size, dispatched.size)
        assertTrue(dispatched.all { it.strokeCount == 2 })
        assertTrue(dispatched.all { it.getStroke(0).startTime == 0L && it.getStroke(1).startTime == 0L })
        assertTrue(dispatched.dropLast(1).all { it.getStroke(0).willContinue() && it.getStroke(1).willContinue() })
        assertFalse(dispatched.last().getStroke(0).willContinue())
        assertFalse(dispatched.last().getStroke(1).willContinue())
        assertEquals(SwipePoint(120f, 10f), plan.steps.last().fingers[1].from)
        assertEquals(SwipePoint(120f, 10f), plan.steps.last().fingers[1].to)
        assertEquals(286L, dispatched.sumOf { it.getStroke(0).duration })
    }

    @Test fun `Stop drains the submitted interval then awaits release instead of continuing the path`() = runTest {
        val submissions = mutableListOf<Pair<GestureDescription, CompletableDeferred<Boolean>>>()
        val work = launch {
            dispatchTimedSwipe(planTimedSwipe(listOf(path()), 1.0), { gesture ->
                CompletableDeferred<Boolean>().also { submissions.add(gesture to it) }.await()
            }, {}, { fail("Unexpected release failure") })
        }
        runCurrent()
        assertEquals(1, submissions.size)
        work.cancel()
        runCurrent()
        assertFalse(work.isCompleted)
        submissions[0].second.complete(true)
        runCurrent()
        assertEquals(2, submissions.size)
        val release = submissions[1].first.getStroke(0)
        assertEquals(1L, release.duration)
        assertFalse(release.willContinue())
        assertFalse(work.isCompleted)
        submissions[1].second.complete(true)
        work.join()
        assertTrue(work.isCancelled)
        assertEquals(2, submissions.size)
    }

    @Test fun `an uncertain dispatch still attempts pointer release and reports an unconfirmed release`() = runTest {
        var submissions = 0
        var failedRelease = false
        val failure = runCatching {
            dispatchTimedSwipe(planTimedSwipe(listOf(path()), 1.0), { submissions++; false }, {}, { failedRelease = true })
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(2, submissions)
        assertTrue(failedRelease)
        assertEquals(1, failure!!.suppressed.size)
    }

    @Test fun `invalid holds speeds counts and total time fail before dispatch`() {
        for (paths in listOf(emptyList(), listOf(listOf(point(1f))),
                listOf(listOf(point(1f, -1), point(2f))), listOf(listOf(point(1f, speed = 0.0), point(2f))),
                listOf(listOf(point(1f, speed = Double.NaN), point(2f))),
                listOf(listOf(point(1f, 60_000), point(21f))), List(11) { path() })) {
            assertTrue(runCatching { planTimedSwipe(paths, 1.0) }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test
    @Config(sdk = [25])
    fun `older Android rejects continued gestures before submitting any touch`() = runTest {
        var submitted = false
        val failure = runCatching {
            dispatchTimedSwipe(planTimedSwipe(listOf(path()), 1.0), { submitted = true; true }, {}, {})
        }.exceptionOrNull()
        assertTrue(failure is UnsupportedOperationException)
        assertFalse(submitted)
    }
}
