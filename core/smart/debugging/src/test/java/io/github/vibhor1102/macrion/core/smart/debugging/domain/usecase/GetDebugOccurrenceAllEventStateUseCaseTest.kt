/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.domain.usecase

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioContent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugEventOccurrenceEventState
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugInitialEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportActionResult.EventStateChange
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportActivity
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOccurrenceSelection
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@OptIn(ExperimentalCoroutinesApi::class)
class GetDebugOccurrenceAllEventStateUseCaseTest {
    @Test
    fun bothEventKindsUseOneScenarioReadAndKeepTheValueBeforeRepeatedChanges() = runTest {
        val screen = mockk<ScreenEvent> {
            every { id } returns Identifier(databaseId = 1)
            every { name } returns "Screen"
            every { enabledOnStart } returns true
            every { priority } returns 3
        }
        val trigger = mockk<TriggerEvent> {
            every { id } returns Identifier(databaseId = 2)
            every { name } returns "Trigger"
            every { enabledOnStart } returns true
        }
        val early = occurrence(10, EventStateChange(1, false))
        val selected = occurrence(20, EventStateChange(1, true), EventStateChange(1, false), EventStateChange(2, false))
        val later = occurrence(30, EventStateChange(2, true))
        val overview = mockk<DebugReportOverview> {
            every { scenarioId } returns 7
            every { initialEvents } returns null
        }
        val debugging = mockk<DebuggingRepository> {
            every { getLastReportActivity() } returns flowOf(
                DebugReportActivity(overview, listOf(early, selected, later), emptyList()),
            )
        }
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(7) } returns ScenarioContent(mockk(), listOf(screen), listOf(trigger), emptyList())
        }

        val result = GetDebugOccurrenceAllEventStateUseCase(repository, debugging)(DebugReportOccurrenceSelection(7, 1, selected)).first()

        assertEquals(listOf(
            DebugEventOccurrenceEventState.Screen(1, "Screen", false, previousValue = false, eventPriority = 3),
            DebugEventOccurrenceEventState.Trigger(2, "Trigger", false, previousValue = true),
        ), result)
        coVerify(exactly = 1) { repository.getScenarioContent(7) }
    }

    @Test
    fun aNewReportUsesTheRecordedNamesAndInitialValuesWithoutReadingTheSavedScenario() = runTest {
        val overlay = DebugInitialEvent(1, "Screen at recording time", screenPriority = 0, enabledOnStart = false)
        val trigger = DebugInitialEvent(2, "Trigger at recording time", screenPriority = null, enabledOnStart = true)
        val overview = mockk<DebugReportOverview> {
            every { scenarioId } returns 7
            every { initialEvents } returns listOf(trigger, overlay)
        }
        val selected = occurrence(20, EventStateChange(1, true), EventStateChange(2, false))
        val debugging = mockk<DebuggingRepository> {
            every { getLastReportActivity() } returns flowOf(
                DebugReportActivity(overview, listOf(selected), emptyList()),
            )
        }
        val repository = mockk<IRepository>()

        val result = GetDebugOccurrenceAllEventStateUseCase(repository, debugging)(DebugReportOccurrenceSelection(7, 0, selected)).first()

        assertEquals(listOf(
            DebugEventOccurrenceEventState.Screen(1, overlay.name, true, previousValue = false, eventPriority = 0),
            DebugEventOccurrenceEventState.Trigger(2, trigger.name, false, previousValue = true),
        ), result)
        coVerify(exactly = 0) { repository.getScenarioContent(any()) }
    }

    @Test
    fun anIdenticalLaterOccurrenceShowsTheEventStateAtThatPosition() = runTest {
        val event = occurrence(20)
        val overview = mockk<DebugReportOverview> {
            every { scenarioId } returns 7
            every { initialEvents } returns listOf(DebugInitialEvent(1, "Trigger", null, false))
        }
        val debugging = mockk<DebuggingRepository> {
            every { getLastReportActivity() } returns flowOf(
                DebugReportActivity(overview, listOf(event, occurrence(20, EventStateChange(1, true)), event.copy()), emptyList()),
            )
        }
        val useCase = GetDebugOccurrenceAllEventStateUseCase(mockk<IRepository>(), debugging)

        assertEquals(false, useCase(DebugReportOccurrenceSelection(7, 0, event)).first().single().currentValue)
        assertEquals(true, useCase(DebugReportOccurrenceSelection(7, 2, event)).first().single().currentValue)
    }

    @Test
    fun aTemporaryLegacyLookupFailureClearsTheEventsAndRetries() = runTest {
        val occurrence = occurrence(20)
        val overview = mockk<DebugReportOverview> {
            every { scenarioId } returns 7
            every { initialEvents } returns null
        }
        val debugging = mockk<DebuggingRepository> {
            every { getLastReportActivity() } returns flowOf(
                DebugReportActivity(overview, listOf(occurrence), emptyList()),
            )
        }
        val trigger = mockk<TriggerEvent> {
            every { id } returns Identifier(databaseId = 2)
            every { name } returns "Timer"
            every { enabledOnStart } returns true
        }
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(7) } throws IllegalStateException("Database unavailable") andThen
                ScenarioContent(mockk(), emptyList(), listOf(trigger), emptyList())
        }

        val states = GetDebugOccurrenceAllEventStateUseCase(repository, debugging)(
            DebugReportOccurrenceSelection(7, 0, occurrence),
        ).take(2).toList()

        assertEquals(listOf(emptyList(), listOf(
            DebugEventOccurrenceEventState.Trigger(2, "Timer", true, previousValue = null),
        )), states)
        coVerify(exactly = 2) { repository.getScenarioContent(7) }
    }

    @Test
    fun discardingTheReportCancelsTheLegacyLookupRetry() = runTest {
        val occurrence = occurrence(20)
        val overview = mockk<DebugReportOverview> {
            every { scenarioId } returns 7
            every { initialEvents } returns null
        }
        val activity = MutableStateFlow<DebugReportActivity?>(
            DebugReportActivity(overview, listOf(occurrence), emptyList()),
        )
        val debugging = mockk<DebuggingRepository> {
            every { getLastReportActivity() } returns activity
        }
        val repository = mockk<IRepository> {
            coEvery { getScenarioContent(7) } throws IllegalStateException("Database unavailable")
        }
        val useCase = GetDebugOccurrenceAllEventStateUseCase(repository, debugging)
        backgroundScope.launch { useCase(DebugReportOccurrenceSelection(7, 0, occurrence)).collect {} }
        runCurrent()

        activity.value = null
        advanceTimeBy(5_001)

        coVerify(exactly = 1) { repository.getScenarioContent(7) }
    }

    private fun occurrence(timestamp: Long, vararg changes: EventStateChange) = DebugReportEventOccurrence.TriggerEvent(
        eventId = 4,
        relativeTimestampMs = timestamp,
        conditionsResults = emptyList(),
        counterChanges = emptyList(),
        eventStateChanges = changes.toList(),
    )
}
