/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.brief

import androidx.lifecycle.ViewModelStore
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.state.TutorialState
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.EditedListState
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.IEditionState
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenConditionsBriefViewModelTest {
    @Test
    fun confirmationDeletesTheSameConditionAfterReorderingAndIgnoresRemovedTargets() = runTest {
        val editingEventId = Identifier(databaseId = 1)
        val event = mockk<ScreenEvent> { every { id } returns editingEventId }
        val target = mockk<ScreenCondition.Color> {
            every { id } returns Identifier(databaseId = 2)
            every { eventId } returns editingEventId
        }
        val other = mockk<ScreenCondition.Color> { every { id } returns Identifier(databaseId = 3) }
        val edited = mockk<ScreenCondition.Color> { every { id } returns target.id }
        var conditions: List<ScreenCondition> = listOf(target, other)
        val state = mockk<IEditionState> {
            every { getEditedEvent() } returns event
            every { getEditedEventConditions<ScreenCondition>() } answers { conditions }
            every { isEditedConditionRequiredByAction() } returns true
            every { editedEventScreenConditionsState } returns flowOf(EditedListState(null, emptyList(), false, false))
        }
        val repository = mockk<EditionRepository>(relaxed = true) {
            every { editionState } returns state
            every { startConditionEdition(any()) } returns true
        }
        val tutorials = mockk<TutorialRepository> {
            every { tutorialState } returns MutableStateFlow<TutorialState>(TutorialState.Stopped)
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = ViewModelStore()
        Dispatchers.setMain(dispatcher)
        try {
            val model = ScreenConditionsBriefViewModel(mockk(), dispatcher, tutorials, mockk(), repository)
            store.put("conditions", model)

            assertEquals(ConditionDeletionResult.REQUIRES_CONFIRMATION, model.deleteScreenCondition(target))
            verify(exactly = 0) { repository.deleteEditedCondition() }

            conditions = listOf(other, edited)
            assertSame(edited, model.findCurrentCondition(target))
            assertEquals(ConditionDeletionResult.DELETED, model.deleteScreenCondition(target, force = true))
            verify(exactly = 1) { repository.startConditionEdition(edited) }
            verify(exactly = 0) { repository.startConditionEdition(other) }

            conditions = listOf(other)
            assertNull(model.findCurrentCondition(target))
            assertEquals(ConditionDeletionResult.MISSING, model.deleteScreenCondition(target, force = true))
            verify(exactly = 1) { repository.deleteEditedCondition() }
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
