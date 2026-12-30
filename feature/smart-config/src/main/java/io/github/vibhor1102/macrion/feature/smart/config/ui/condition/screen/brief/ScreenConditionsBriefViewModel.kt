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
package io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.brief

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.graphics.Rect
import androidx.annotation.ColorInt
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.ItemBrief
import io.github.vibhor1102.macrion.core.domain.ext.BRIEF_CONDITION_PREVIEW_MAX_PX
import io.github.vibhor1102.macrion.core.domain.ext.getConditionPreviewBitmap
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.IN_AREA
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.state.TutorialState
import io.github.vibhor1102.macrion.core.ui.views.itembrief.ItemBriefDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ColorConditionDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ImageConditionBriefRenderingType
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ImageConditionDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.TextConditionDescription
import io.github.vibhor1102.macrion.feature.smart.config.data.ScenarioEditor
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.EditedListState
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.formatters.toEffectDescription
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.formatters.toNaturalDisplayString
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.condition.toUiScreenCondition

import dagger.hilt.android.qualifiers.ApplicationContext

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

import javax.inject.Inject


internal enum class ConditionDeletionResult {
    DELETED, MISSING, REQUIRES_CONFIRMATION,
}

class ScreenConditionsBriefViewModel @Inject constructor(
    @ApplicationContext context: Context,
    @param:Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    tutorialRepository: TutorialRepository,
    bitmapRepository: BitmapRepository,
    private val editionRepository: EditionRepository,
) : ViewModel() {

    internal val currentEventDraft: ScenarioEditor.EventDraft? get() = editionRepository.currentEventDraft

    private val editedConditions: Flow<EditedListState<ScreenCondition>> =
        editionRepository.editionState.editedEventScreenConditionsState

    private val currentFocusItemIndex: MutableStateFlow<Int> = MutableStateFlow(0)
    private val focusedCondition: StateFlow<Pair<ScreenCondition, Bitmap?>?> =
        combine(currentFocusItemIndex, editedConditions) { focusedIndex, conditions ->
            val conditionList = conditions.value ?: return@combine null
            if (focusedIndex !in conditionList.indices) return@combine null

            val condition = conditionList[focusedIndex]
            condition to (if (condition is ScreenCondition.Image) bitmapRepository.getConditionPreviewBitmap(
                condition = condition,
                maxDimensionPx = BRIEF_CONDITION_PREVIEW_MAX_PX,
            ) else null)
        }.flowOn(ioDispatcher).stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val conditionVisualization: Flow<ItemBriefDescription?> = focusedCondition.map { focusedCondition ->
        when (val condition = focusedCondition?.first) {
            is ScreenCondition.Color ->
                condition.toColorItemDescription()
            is ScreenCondition.Image ->
                condition.toImageItemDescription(focusedCondition.second)
            is ScreenCondition.Number ->
                condition.toTextItemDescription(context)
            is ScreenCondition.Text ->
                condition.toTextItemDescription()
            null -> null
        }
    }

    val conditionBriefList: Flow<List<ItemBrief>> = editedConditions.map { conditions ->
        val conditionList = conditions.value ?: emptyList()
        conditionList.mapIndexed { index, condition ->
            ItemBrief(
                condition.id,
                condition.toUiScreenCondition(context, shortThreshold = false, inError = !conditions.itemValidity[index]),
            )
        }
    }

    val isTutorialModeEnabled: Flow<Boolean> =
        tutorialRepository.tutorialState.map { it is TutorialState.Started }

    fun setFocusedItemIndex(index: Int) {
        currentFocusItemIndex.value = index
    }

    internal fun findCurrentCondition(target: ScreenCondition): ScreenCondition? {
        val state = editionRepository.editionState
        val event = state.getEditedEvent() as? ScreenEvent
        if (event?.id != target.eventId) return null
        return state.getEditedEventConditions<ScreenCondition>()?.firstOrNull { it.id == target.id }
    }

    internal fun deleteScreenCondition(
        draft: ScenarioEditor.EventDraft,
        target: ScreenCondition,
        force: Boolean = false,
    ): ConditionDeletionResult {
        if (currentEventDraft !== draft) return ConditionDeletionResult.MISSING
        val condition = findCurrentCondition(target) ?: return ConditionDeletionResult.MISSING
        if (!editionRepository.startConditionEdition(condition)) return ConditionDeletionResult.MISSING
        if (!force && editionRepository.editionState.isEditedConditionRequiredByAction()) {
            editionRepository.stopConditionEdition()
            return ConditionDeletionResult.REQUIRES_CONFIRMATION
        }

        editionRepository.deleteEditedCondition()
        return ConditionDeletionResult.DELETED
    }

    fun getEditedScenario(): Scenario? = editionRepository.editionState.getScenario()
    fun startConditionEdition(condition: Condition): Boolean = editionRepository.startConditionEdition(condition)
    fun upsertEditedCondition() = editionRepository.upsertEditedCondition()
    fun removeEditedCondition() = editionRepository.deleteEditedCondition()
    fun dismissEditedCondition() = editionRepository.stopConditionEdition()

    internal fun updateConditionThreshold(
        draft: ScenarioEditor.EventDraft,
        previewedCondition: ScreenCondition,
        newThreshold: Int,
    ) {
        if (currentEventDraft !== draft) return
        val state = editionRepository.editionState
        if (state.getEditedCondition<Condition>() != null) return
        val condition = findCurrentCondition(previewedCondition) ?: return
        if (condition.threshold == newThreshold) return

        editionRepository.apply {
            if (!startConditionEdition(condition)) return
            updateEditedCondition(condition.copyCondition(threshold = newThreshold))
            upsertEditedCondition()
            stopConditionEdition()
        }
    }

    internal fun updateConditionsOrder(draft: ScenarioEditor.EventDraft, order: List<Identifier>) =
        editionRepository.reorderScreenConditions(draft, order)

    fun createColorCondition(context: Context, position: PointF, @ColorInt color: Int): ScreenCondition.Color? {
        if (editionRepository.editionState.getEditedEvent() !is ScreenEvent) return null
        val x = position.x.toInt()
        val y = position.y.toInt()
        return editionRepository.editedItemsBuilder.createNewColorCondition(context, color, Rect(x, y, x + 1, y + 1))
    }

    fun createTextCondition(context: Context): ScreenCondition.Text? {
        if (editionRepository.editionState.getEditedEvent() !is ScreenEvent) return null
        return editionRepository.editedItemsBuilder.createNewTextCondition(context)
    }

    fun createNumberCondition(context: Context): ScreenCondition.Number? {
        if (editionRepository.editionState.getEditedEvent() !is ScreenEvent) return null
        return editionRepository.editedItemsBuilder.createNewNumberCondition(context)
    }
}

private fun ScreenCondition.Color.toColorItemDescription(): ColorConditionDescription =
    ColorConditionDescription(
        conditionColor = color,
        conditionPosition = PointF(detectionArea.left.toFloat(), detectionArea.top.toFloat()),
    )

private fun ScreenCondition.Image.toImageItemDescription(bitmap: Bitmap?): ImageConditionDescription =
    ImageConditionDescription(
        conditionBitmap = bitmap,
        conditionDetectionType = when (detectionType) {
            EXACT -> ImageConditionBriefRenderingType.EXACT
            IN_AREA -> ImageConditionBriefRenderingType.AREA
            else -> ImageConditionBriefRenderingType.WHOLE_SCREEN
        },
        conditionPosition = area,
        conditionDetectionArea =
            when (detectionType) {
                EXACT -> area
                IN_AREA -> detectionArea
                else -> null
            },
    )

private fun ScreenCondition.Text.toTextItemDescription(): TextConditionDescription =
    TextConditionDescription(
        conditionText = text,
        conditionDetectionArea = detectionArea,
    )

private fun ScreenCondition.Number.toTextItemDescription(context: Context): TextConditionDescription =
    TextConditionDescription(
        conditionText = comparisonOperation.toEffectDescription(
            context = context,
            operand = counterValue.toNaturalDisplayString(),
        ),
        conditionDetectionArea = detectionArea,
    )
