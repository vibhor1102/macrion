/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.debugging.domain.usecase

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventOccurrence
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GetDebugLiveDetectionResultUseCaseTest {
    @Test
    fun droppingUnfulfilledEventsStillDeliversExplicitClears() = runTest {
        val positive = mockk<DebugLiveEventOccurrence> {
            every { fulfilled } returns true
            every { processingDurationMs } returns 20
            every { event } returns mockk { every { actions } returns emptyList() }
        }
        val negative = mockk<DebugLiveEventOccurrence> { every { fulfilled } returns false }
        val upstream = MutableStateFlow<DebugLiveEventOccurrence?>(null)
        val repository = mockk<DebuggingRepository> {
            every { lastImageEventProcessed } returns upstream
        }
        val results = mutableListOf<DebugLiveEventOccurrence?>()
        val useCase = GetDebugLiveDetectionResultUseCase(repository)
        backgroundScope.launch { useCase().collect { results += it } }
        runCurrent()

        upstream.value = positive
        runCurrent()
        upstream.value = negative
        runCurrent()
        upstream.value = null
        runCurrent()

        assertEquals(listOf(null, positive, null), results)
    }

    @Test
    fun veryLongActionDurationsDoNotWrapAndHideTheLiveMatch() = runTest {
        val eventId = Identifier(databaseId = 1)
        val wait = Pause(Identifier(databaseId = 2), eventId, "Wait", 0, Long.MAX_VALUE)
        val positive = mockk<DebugLiveEventOccurrence> {
            every { fulfilled } returns true
            every { processingDurationMs } returns 20
            every { event } returns mockk { every { actions } returns listOf(wait) }
        }
        val upstream = MutableStateFlow<DebugLiveEventOccurrence?>(positive)
        val repository = mockk<DebuggingRepository> {
            every { lastImageEventProcessed } returns upstream
        }
        val results = mutableListOf<DebugLiveEventOccurrence?>()
        backgroundScope.launch { GetDebugLiveDetectionResultUseCase(repository)().collect { results += it } }
        runCurrent()

        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(listOf(positive), results)

        upstream.value = null
        runCurrent()
        assertEquals(listOf(positive, null), results)
    }
}
