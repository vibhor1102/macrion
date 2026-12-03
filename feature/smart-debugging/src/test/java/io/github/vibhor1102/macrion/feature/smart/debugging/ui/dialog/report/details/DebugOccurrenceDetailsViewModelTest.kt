/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@OptIn(ExperimentalCoroutinesApi::class)
class DebugOccurrenceDetailsViewModelTest {
    private val occurrence = DebugReportEventOccurrence.ScreenEvent(
        eventId = 12,
        relativeTimestampMs = 10,
        conditionsResults = emptyList(),
        counterChanges = emptyList(),
        eventStateChanges = emptyList(),
        frameNumber = 1,
    )

    @Test
    fun anotherOccurrenceOfTheSameEventReusesTheResolvedMetadata() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val repository = mock<IRepository>()
            val event = mock<ScreenEvent>()
            whenever(repository.getEvent(5, 12)).thenReturn(event)
            val factory = viewModelFactory { initializer { DebugReportEventOccurrenceDetailsViewModel(repository) } }
            val model = ViewModelProvider.create(store, factory)[DebugReportEventOccurrenceDetailsViewModel::class]

            model.setOccurrence(5, occurrence)
            val resolved = model.uiState.first { it != DebugReportEventOccurrenceUiState.Loading }
            model.setOccurrence(5, occurrence.copy(relativeTimestampMs = 20))
            runCurrent()

            assertEquals(DebugReportEventOccurrenceUiState.Available(event), resolved)
            assertEquals(resolved, model.uiState.value)
            verify(repository).getEvent(5, 12)
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aTemporaryLookupFailureRecoversForTheOpenOccurrence() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val repository = mock<IRepository>()
            val event = mock<ScreenEvent>()
            whenever(repository.getEvent(5, 12))
                .thenThrow(IllegalStateException("Database unavailable"))
                .thenReturn(event)
            val factory = viewModelFactory { initializer { DebugReportEventOccurrenceDetailsViewModel(repository) } }
            val model = ViewModelProvider.create(store, factory)[DebugReportEventOccurrenceDetailsViewModel::class]
            model.setOccurrence(5, occurrence)
            val observer = backgroundScope.launch { model.uiState.collect {} }
            runCurrent()
            assertEquals(DebugReportEventOccurrenceUiState.Unavailable, model.uiState.value)

            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(DebugReportEventOccurrenceUiState.Available(event), model.uiState.value)
            observer.cancel()
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aDeletedEventFinishesLoadingWithAnUnavailableState() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val repository = mock<IRepository>()
            whenever(repository.getEvent(5, 12)).thenReturn(null)
            val factory = viewModelFactory { initializer { DebugReportEventOccurrenceDetailsViewModel(repository) } }
            val model = ViewModelProvider.create(store, factory)[DebugReportEventOccurrenceDetailsViewModel::class]

            model.setOccurrence(5, occurrence)

            assertEquals(
                DebugReportEventOccurrenceUiState.Unavailable,
                model.uiState.first { it != DebugReportEventOccurrenceUiState.Loading },
            )
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}
