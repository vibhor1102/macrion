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
package io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy

import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.model.EventChildrenForCopy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import javax.inject.Inject

class GetActionsForCopyUseCase @Inject constructor(
    @Dispatcher(IO) dispatcherIo: CoroutineDispatcher,
    editionRepository: EditionRepository,
    smartRepository: IRepository,
) {
    private val edition = editionRepository.editionState
    private val savedActions = smartRepository.allActions.observeSavedCopySources(dispatcherIo, "actions")

    operator fun invoke(): Flow<EventChildrenForCopy<Action>> = combine(
        edition.allEditedEventsFlow,
        edition.editedEventState,
        savedActions,
    ) { scenarioEvents, eventState, saved ->
        val current = eventState.value
        groupCopyableEventChildren(
            currentEventId = current?.id,
            currentEventChildren = current?.actions.orEmpty(),
            scenarioEvents = scenarioEvents,
            scenarioChildren = scenarioEvents.flatMap(Event::actions),
            savedChildren = saved,
            parentId = Action::eventId,
        )
    }
}
