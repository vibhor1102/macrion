/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.availability

import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.EditedListState
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.IEditionState

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class IsTriggerEventCopyAvailableUseCaseTest {

    private val editedTriggerEventsStateFlow = MutableStateFlow(
        EditedListState<TriggerEvent>(value = null, itemValidity = emptyList(), hasChanged = false, canBeSaved = false)
    )
    private val savedItemsFlow = MutableStateFlow(false)

    private val mockEditionState: IEditionState = mockk()
    private val mockEditionRepository: EditionRepository = mockk {
        every { editionState } returns mockEditionState
    }
    private val mockSmartRepository: IRepository = mockk()

    private lateinit var useCase: IsTriggerEventCopyAvailableUseCase

    @OptIn(ExperimentalCoroutinesApi::class)
    @Before
    fun setUp() {
        every { mockEditionState.editedTriggerEventsState } returns editedTriggerEventsStateFlow
        every { mockSmartRepository.hasSavedTriggerEvents } returns savedItemsFlow
        useCase = IsTriggerEventCopyAvailableUseCase(
            dispatcherIo = UnconfinedTestDispatcher(),
            editionRepository = mockEditionRepository,
            smartRepository = mockSmartRepository,
        )
    }

    @Test
    fun `no edited events and no db events returns false`() = runTest {
        mockEditedEvents(emptyList())
        mockSavedItemsAvailable(false)

        assertFalse(useCase().first())
    }

    @Test
    fun `edited trigger events exist returns true`() = runTest {
        mockEditedEvents(listOf(mockk(relaxed = true)))
        mockSavedItemsAvailable(false)

        assertTrue(useCase().first())
    }

    @Test
    fun `database trigger events exist returns true`() = runTest {
        mockEditedEvents(emptyList())
        mockSavedItemsAvailable(true)

        assertTrue(useCase().first())
    }

    @Test
    fun `both edited and database trigger events exist returns true`() = runTest {
        mockEditedEvents(listOf(mockk(relaxed = true)))
        mockSavedItemsAvailable(true)

        assertTrue(useCase().first())
    }

    @Test
    fun `null edited events list returns false when db is empty`() = runTest {
        editedTriggerEventsStateFlow.value = EditedListState(value = null, itemValidity = emptyList(), hasChanged = false, canBeSaved = false)
        mockSavedItemsAvailable(false)

        assertFalse(useCase().first())
    }

    // region helpers

    private fun mockEditedEvents(events: List<TriggerEvent>) {
        editedTriggerEventsStateFlow.value = EditedListState(
            value = events,
            itemValidity = List(events.size) { true },
            hasChanged = false,
            canBeSaved = true,
        )
    }

    private fun mockSavedItemsAvailable(available: Boolean) {
        savedItemsFlow.value = available
    }

    // endregion
}
