/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.swipe

import io.github.vibhor1102.macrion.core.domain.model.action.PositionCounters
import io.github.vibhor1102.macrion.core.domain.model.action.isPositionConfigured

import android.content.Context
import android.content.SharedPreferences

import androidx.core.content.edit
import android.graphics.Point
import io.github.vibhor1102.macrion.core.base.gesture.SwipePath

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.utils.getEventConfigPreferences
import io.github.vibhor1102.macrion.feature.smart.config.utils.putSwipeDurationConfig

import dagger.hilt.android.qualifiers.ApplicationContext

import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

@OptIn(FlowPreview::class)
class SwipeViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val editionRepository: EditionRepository,
) : ViewModel() {

    /** The action being configured by the user. */
    private val configuredSwipe = editionRepository.editionState.editedActionState
        .mapNotNull { action -> action.value }
        .filterIsInstance<Swipe>()

    private val editedActionHasChanged: StateFlow<Boolean> =
        editionRepository.editionState.editedActionState
            .map { it.hasChanged }
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Event configuration shared preferences. */
    private val sharedPreferences: SharedPreferences = context.getEventConfigPreferences()

    /** Tells if the user is currently editing an action. If that's not the case, dialog should be closed. */
    val isEditingAction: Flow<Boolean> = editionRepository.isEditingAction
        .distinctUntilChanged()
        .debounce(1000.milliseconds)

    val uiState: StateFlow<SwipeUiState?> = editionRepository.editionState.editedActionState
        .mapNotNull { actionState ->
            val swipe = actionState.value as? Swipe ?: return@mapNotNull null
            swipe.toDialogUiState(
                context = context,
                hasUnsavedModifications = actionState.hasChanged,
                canBeSaved = actionState.canBeSaved,
            )
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val counterNames get() = editionRepository.editionState.getAllEditedCounters().map { it.counterName }

    fun setPositionCounters(from: Boolean, value: PositionCounters?) {
        getEditedSwipe()?.let { swipe -> editionRepository.updateEditedAction(
            if (from) swipe.copy(fromCounters = value, path = swipe.path.takeIf { value == null })
            else swipe.copy(toCounters = value, path = swipe.path.takeIf { value == null })
        ) }
    }

    fun getEditedSwipe(): Swipe? =
        editionRepository.editionState.getEditedAction<Swipe>()

    fun hasUnsavedModifications(): Boolean =
        editedActionHasChanged.value

    /**
     * Set the name of the swipe.
     * @param name the new name.
     */
    fun setName(name: String) {
        editionRepository.editionState.getEditedAction<Swipe>()?.let { swipe ->
            editionRepository.updateEditedAction(swipe.copy(name = "" + name))
        }
    }

    /**
     * Set the start and end positions of the swipe.
     * @param from the new start position.
     * @param to the new end position.
     */
    fun setPositions(from: Point, to: Point, path: SwipePath? = null) {
        editionRepository.editionState.getEditedAction<Swipe>()?.let { swipe ->
            editionRepository.updateEditedAction(swipe.copy(from = from, to = to, path = path,
                fromCounters = swipe.fromCounters.takeIf { path == null }, toCounters = swipe.toCounters.takeIf { path == null }))
        }
    }

    /**
     * Set the duration of the swipe.
     * @param durationMs the new duration in milliseconds.
     */
    fun setSwipeDuration(durationMs: Long?) {
        editionRepository.editionState.getEditedAction<Swipe>()?.let { swipe ->
            editionRepository.updateEditedAction(swipe.copy(swipeDuration = durationMs))
        }
    }

    fun setWaitBeforeMs(waitBeforeMs: Long?) {
        editionRepository.editionState.getEditedAction<Swipe>()?.let { swipe ->
            editionRepository.updateEditedAction(swipe.copy(waitBeforeMs = waitBeforeMs))
        }
    }

    fun setWaitAfterMs(waitAfterMs: Long?) {
        editionRepository.editionState.getEditedAction<Swipe>()?.let { swipe ->
            editionRepository.updateEditedAction(swipe.copy(waitAfterMs = waitAfterMs))
        }
    }

    fun saveLastConfig() {
        editionRepository.editionState.getEditedAction<Swipe>()?.let { swipe ->
            sharedPreferences.edit { putSwipeDurationConfig(swipe.swipeDuration ?: 0) }
        }
    }

    private fun Swipe.toDialogUiState(
        context: Context,
        hasUnsavedModifications: Boolean,
        canBeSaved: Boolean,
    ): SwipeUiState {
        val hasPositions = isPositionConfigured(from, fromCounters) &&
            isPositionConfigured(to, toCounters)
        return SwipeUiState(
            configuredAction = this,
            canBeSaved = canBeSaved,
            hasUnsavedModifications = hasUnsavedModifications,
            name = name,
            nameError = name?.isEmpty() ?: true,
            swipeDuration = swipeDuration?.toString(),
            swipeDurationError = (swipeDuration ?: -1) <= 0,
            positionsDescription = if (fromCounters != null || toCounters != null)
                context.getString(R.string.coordinate_counters_title)
            else if (hasPositions)
                context.getString(R.string.field_swipe_positions_desc, from!!.x, from!!.y, to!!.x, to!!.y)
            else
                context.getString(R.string.generic_select_the_position),
            positionsError = !hasPositions,
            waitBeforeMs = waitBeforeMs?.toString(),
            waitAfterMs = waitAfterMs?.toString(),
        )
    }
}
