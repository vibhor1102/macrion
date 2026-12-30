/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportActivity
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import io.github.vibhor1102.macrion.feature.smart.debugging.R
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.filter.DebugReportTimelineFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class DebugReportTimelineRowsTests {
    @Test
    fun filteredAndDeletedEventsStillSupplyTimingBoundaries() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val event = TriggerEvent(
            id = Identifier(databaseId = 2),
            scenarioId = Identifier(databaseId = 1),
            name = "Timer",
            conditionOperator = AND,
            actions = listOf(Pause(Identifier(databaseId = 3), Identifier(databaseId = 2), priority = 0)),
        )
        val occurrences = listOf(
            occurrence(eventId = 2, detectedAtMs = 10, completedAtMs = 20),
            occurrence(eventId = 4, detectedAtMs = 30, completedAtMs = 40),
            occurrence(eventId = 2, detectedAtMs = 50, completedAtMs = 60),
            occurrence(eventId = 2, detectedAtMs = 70, completedAtMs = 95),
        )

        val report = DebugReportActivity(
            overview = DebugReportOverview(
                scenarioId = 1,
                duration = 95.milliseconds,
                frameCount = 0,
                averageFrameProcessingDuration = 0.milliseconds,
                imageEventFulfilledCount = 0,
                triggerEventFulfilledCount = 4,
                counterNames = emptySet(),
            ),
            occurrences = occurrences,
            initialCounters = emptyList(),
            revision = 7,
        )
        val state = report.toTimelineUiState(
            context, emptyList(), listOf(event),
            filters = listOf(DebugReportTimelineFilter.Time(30, 70)),
        ) as DebugReportTimelineUiState.Available

        val (first, second) = state.eventsOccurrences
        assertEquals(listOf(2, 3), state.eventsOccurrences.map { it.selection.index })
        assertEquals(7L, first.selection.reportRevision)
        assertEquals(1L, first.selection.scenarioId)
        assertEquals(70L, state.durationMs)
        assertEquals(1, state.activeFilterCount)
        assertEquals("+10.0", first.detectingDurationValue)
        assertEquals("+25.0", second.actionsDurationValue)
        assertEquals(listOf(io.github.vibhor1102.macrion.core.ui.R.drawable.ic_wait), first.actions.map { it.iconRes })
        assertSame(first.actions, second.actions)
    }

    private fun occurrence(eventId: Long, detectedAtMs: Long, completedAtMs: Long) =
        DebugReportEventOccurrence.TriggerEvent(
            eventId = eventId,
            relativeTimestampMs = detectedAtMs,
            detectedAtNs = detectedAtMs * 1_000_000,
            actionsCompletedAtNs = completedAtMs * 1_000_000,
            conditionsResults = emptyList(),
            counterChanges = emptyList(),
            eventStateChanges = emptyList(),
        )
}
