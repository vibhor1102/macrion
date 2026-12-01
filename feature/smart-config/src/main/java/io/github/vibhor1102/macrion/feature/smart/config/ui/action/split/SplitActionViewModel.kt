/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.split

import android.content.Context
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.core.base.gesture.MAX_TOUCH_STROKES
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.core.domain.model.action.isValidMultiTouchChildForEvent
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.ui.action.click.buildClickPositionUiState
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.condition.UiScreenCondition
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.condition.toUiScreenCondition
import io.github.vibhor1102.macrion.feature.smart.config.utils.getEventConfigPreferences
import io.github.vibhor1102.macrion.feature.smart.config.utils.putClickPressDurationConfig
import io.github.vibhor1102.macrion.feature.smart.config.utils.putSwipeDurationConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

@OptIn(kotlinx.coroutines.FlowPreview::class)
class SplitActionViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val bitmapRepository: BitmapRepository,
    private val editionRepository: EditionRepository,
) : ViewModel() {

    private val editedActionHasChanged: StateFlow<Boolean> =
        editionRepository.editionState.editedActionState
            .map { it.hasChanged }
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val isEditingAction: Flow<Boolean> = editionRepository.isEditingAction
        .distinctUntilChanged()
        .debounce(1000.milliseconds)

    val uiState: StateFlow<SplitActionUiState?> = combine(
        editionRepository.editionState.editedActionState,
        editionRepository.editionState.editedEventState,
        editionRepository.editionState.editedEventScreenConditionsState,
    ) { actionState, eventState, conditionsState ->
        val split = actionState.value as? SplitAction ?: return@combine null
        split.toUiState(
            context = context,
            canBeSaved = actionState.canBeSaved,
            event = eventState.value,
            availableConditions = conditionsState.value.orEmpty().filter { it.shouldBeDetected }
                .map { it.toUiScreenCondition(context, shortThreshold = true, inError = !it.isComplete()) },
        )
    }.flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val counterNames get() = editionRepository.editionState.getAllEditedCounters().map { it.counterName }

    fun getEditedSplit(): SplitAction? =
        editionRepository.editionState.getEditedAction<Action>() as? SplitAction

    fun hasUnsavedModifications(): Boolean =
        editedActionHasChanged.value

    fun setName(name: String) {
        getEditedSplit()?.let { split ->
            editionRepository.updateEditedAction(split.copy(name = name))
        }
    }

    fun addSwipe(): Int? {
        getEditedSplit()?.let { split ->
            if (split.subActions.size >= MAX_TOUCH_STROKES) return null
            val eventId = split.eventId
            val subIndex = split.subActions.size
            val duration = editionRepository.editedItemsBuilder.defaultValues.swipeDuration(context)
            val newSwipe = Swipe(
                id = editionRepository.editedItemsBuilder.actionsIdCreator.generateNewIdentifier(),
                eventId = eventId,
                name = context.getString(R.string.item_swipe_title) + " ${subIndex + 1}",
                from = null,
                to = null,
                swipeDuration = duration,
                priority = subIndex,
            )
            editionRepository.addSubAction(newSwipe)
            return subIndex
        }
        return null
    }

    fun addClick(): Int? {
        getEditedSplit()?.let { split ->
            if (split.subActions.size >= MAX_TOUCH_STROKES) return null
            val eventId = split.eventId
            val subIndex = split.subActions.size
            val duration = editionRepository.editedItemsBuilder.defaultValues.clickPressDuration(context)
            val newClick = Click(
                id = editionRepository.editedItemsBuilder.actionsIdCreator.generateNewIdentifier(),
                eventId = eventId,
                name = context.getString(R.string.item_click_title) + " ${subIndex + 1}",
                pressDuration = duration,
                positionType = Click.PositionType.USER_SELECTED,
                position = null,
                priority = subIndex,
            )
            editionRepository.addSubAction(newClick)
            return subIndex
        }
        return null
    }

    fun removeSubActionByKey(parentId: Identifier, key: String) {
        val parent = getEditedSplit()?.takeIf { it.id == parentId } ?: return
        val index = parent.subActions.indexOfFirst { it.id.toString() == key }
        if (index >= 0) editionRepository.removeSubAction(index)
    }

    fun getEditedSubAction(parentId: Identifier, childId: Identifier): Action? =
        getEditedSplit()?.takeIf { it.id == parentId }?.subActions?.firstOrNull { it.id == childId }

    fun updateSubAction(parentId: Identifier, childId: Identifier, change: (Action) -> Action) {
        val parent = getEditedSplit()?.takeIf { it.id == parentId } ?: return
        val index = parent.subActions.indexOfFirst { it.id == childId }
        val child = parent.subActions.getOrNull(index) ?: return
        val updated = change(child)
        if (updated.id != child.id || updated == child) return
        val updatedParent = parent.copy(
            subActions = parent.subActions.toMutableList().apply { set(index, updated) },
        )
        editionRepository.updateEditedAction(updatedParent)
    }

    fun unsplit() {
        getEditedSplit()?.let { split ->
            editionRepository.unsplitAction(split)
        }
    }

    fun save() {
        editionRepository.upsertEditedAction()
    }

    fun saveLastChildDurations() {
        val children = getEditedSplit()?.subActions ?: return
        context.getEventConfigPreferences().edit {
            children.filterIsInstance<Click>().lastOrNull()?.pressDuration?.let { putClickPressDurationConfig(it) }
            children.filterIsInstance<Swipe>().lastOrNull()?.swipeDuration?.let { putSwipeDurationConfig(it) }
        }
    }

    fun delete() {
        editionRepository.deleteEditedAction()
    }

    fun dismiss() {
        editionRepository.stopActionEdition()
    }

    private suspend fun SplitAction.toUiState(
        context: Context,
        canBeSaved: Boolean,
        event: Event?,
        availableConditions: List<UiScreenCondition>,
    ): SplitActionUiState {
        val items = subActions.mapIndexed { index, stroke ->
            val name = when (stroke) {
                is Click -> stroke.name ?: "${context.getString(R.string.item_click_title)} ${index + 1}"
                is Swipe -> stroke.name ?: "${context.getString(R.string.item_swipe_title)} ${index + 1}"
                else -> stroke.name ?: "Action ${index + 1}"
            }
            SubActionItemUiState(
                name = name,
                isComplete = stroke.isValidMultiTouchChildForEvent(event),
                action = stroke,
                clickPositionState = if (stroke is Click && event != null) {
                    buildClickPositionUiState(context, event, stroke, availableConditions, bitmapRepository)
                } else null,
            )
        }

        return SplitActionUiState(
            id = id,
            name = name.orEmpty(),
            nameError = name.isNullOrBlank(),
            canBeSaved = canBeSaved,
            subActions = items,
            canDeleteSubAction = subActions.size > 2,
            canUnsplit = editionRepository.editionState.getEditedEventActions<Action>()?.any { it.id == id } == true,
            event = event,
            availableConditions = availableConditions,
        )
    }
}
