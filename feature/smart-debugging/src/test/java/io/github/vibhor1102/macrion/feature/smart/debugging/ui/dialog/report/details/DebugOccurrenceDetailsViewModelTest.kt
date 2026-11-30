/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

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
    fun reopeningTheSameOccurrenceReusesTheResolvedMetadata() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val repository = mock<IRepository>()
            val event = mock<ScreenEvent>()
            whenever(event.id).thenReturn(Identifier(databaseId = 12))
            whenever(repository.getScreenEvents(5)).thenReturn(listOf(event))
            val factory = viewModelFactory { initializer { DebugReportEventOccurrenceDetailsViewModel(repository) } }
            val model = ViewModelProvider.create(store, factory)[DebugReportEventOccurrenceDetailsViewModel::class]

            model.setOccurrence(5, occurrence)
            val resolved = model.uiState.first { it != DebugReportEventOccurrenceUiState.Loading }
            model.setOccurrence(5, occurrence)
            runCurrent()

            assertEquals(DebugReportEventOccurrenceUiState.Available(event), resolved)
            assertEquals(resolved, model.uiState.value)
            verify(repository).getScreenEvents(5)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aDeletedEventFinishesLoadingWithAnUnavailableState() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val repository = mock<IRepository>()
            whenever(repository.getScreenEvents(5)).thenReturn(emptyList())
            val factory = viewModelFactory { initializer { DebugReportEventOccurrenceDetailsViewModel(repository) } }
            val model = ViewModelProvider.create(store, factory)[DebugReportEventOccurrenceDetailsViewModel::class]

            model.setOccurrence(5, occurrence)

            assertEquals(
                DebugReportEventOccurrenceUiState.Unavailable,
                model.uiState.first { it != DebugReportEventOccurrenceUiState.Loading },
            )
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
