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
import android.graphics.Point
import android.graphics.PointF
import android.graphics.Rect
import androidx.annotation.ColorInt
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.base.extensions.reorderedByIds
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.ItemBrief
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.domain.ext.getConditionBitmap
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.IN_AREA
import io.github.vibhor1102.macrion.core.domain.model.WHOLE_SCREEN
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
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.EditedListState
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.formatters.toEffectDescription
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.formatters.toNaturalDisplayString
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.condition.toUiScreenCondition

import dagger.hilt.android.qualifiers.ApplicationContext

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import javax.inject.Inject


internal enum class ConditionDeletionResult {
    DELETED, MISSING, REQUIRES_CONFIRMATION,
}

class ScreenConditionsBriefViewModel @Inject constructor(
    @ApplicationContext context: Context,
    @param:Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    private val displayConfigManager: DisplayConfigManager,
    tutorialRepository: TutorialRepository,
    bitmapRepository: BitmapRepository,
    private val editionRepository: EditionRepository,
) : ViewModel() {

    private val editedConditions: Flow<EditedListState<ScreenCondition>> =
        editionRepository.editionState.editedEventScreenConditionsState

    private val currentFocusItemIndex: MutableStateFlow<Int> = MutableStateFlow(0)
    private val focusedCondition: StateFlow<Pair<ScreenCondition, Bitmap?>?> =
        combine(currentFocusItemIndex, editedConditions) { focusedIndex, conditions ->
            val conditionList = conditions.value ?: return@combine null
            if (focusedIndex !in conditionList.indices) return@combine null

            val condition = conditionList[focusedIndex]
            condition to (if (condition is ScreenCondition.Image) bitmapRepository.getConditionBitmap(condition) else null)
        }.flowOn(ioDispatcher).stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val conditionVisualization: Flow<ItemBriefDescription?> = focusedCondition.map { focusedCondition ->
        when (val condition = focusedCondition?.first) {
            is ScreenCondition.Color ->
                condition.toColorItemDescription()
            is ScreenCondition.Image ->
                condition.toImageItemDescription(displayConfigManager.displayConfig.sizePx, focusedCondition.second)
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

    internal fun deleteScreenCondition(target: ScreenCondition, force: Boolean = false): ConditionDeletionResult {
        val state = editionRepository.editionState
        val event = state.getEditedEvent() as? ScreenEvent
        if (event?.id != target.eventId) return ConditionDeletionResult.MISSING
        val condition = state.getEditedEventConditions<ScreenCondition>()?.firstOrNull { it.id == target.id }
            ?: return ConditionDeletionResult.MISSING

        editionRepository.startConditionEdition(condition)
        if (!force && state.isEditedConditionRequiredByAction()) {
            editionRepository.stopConditionEdition()
            return ConditionDeletionResult.REQUIRES_CONFIRMATION
        }

        editionRepository.deleteEditedCondition()
        return ConditionDeletionResult.DELETED
    }

    fun getEditedScenario(): Scenario? = editionRepository.editionState.getScenario()
    fun startConditionEdition(condition: Condition) = editionRepository.startConditionEdition(condition)
    fun upsertEditedCondition() = editionRepository.upsertEditedCondition()
    fun removeEditedCondition() = editionRepository.deleteEditedCondition()
    fun dismissEditedCondition() = editionRepository.stopConditionEdition()

    fun updateConditionThreshold(scenarioId: Identifier, previewedCondition: ScreenCondition, newThreshold: Int) {
        val state = editionRepository.editionState
        val event = state.getEditedEvent() as? ScreenEvent ?: return
        if (getEditedScenario()?.id != scenarioId || event.id != previewedCondition.eventId) return
        if (state.getEditedCondition<Condition>() != null) return
        val condition = state.getEditedEventConditions<ScreenCondition>()
            ?.firstOrNull { it.id == previewedCondition.id } ?: return
        if (condition.threshold == newThreshold) return

        editionRepository.apply {
            startConditionEdition(condition)
            updateEditedCondition(condition.copyCondition(threshold = newThreshold))
            upsertEditedCondition()
            stopConditionEdition()
        }
    }

    fun updateConditionsOrder(order: List<Identifier>) {
        val current = editionRepository.editionState.getEditedEventConditions<ScreenCondition>() ?: return
        current.reorderedByIds(order)?.let(editionRepository::updateScreenConditionsOrder)
    }

    fun createColorCondition(context: Context, position: PointF, @ColorInt color: Int, completed: (ScreenCondition.Color) -> Unit) {
         viewModelScope.launch(Dispatchers.IO) {
             val condition = editionRepository.editedItemsBuilder.createNewColorCondition(
                 context = context,
                 color = color,
                 detectionArea = Rect(
                     position.x.toInt(), position.y.toInt(),
                     position.x.toInt() + 1, position.y.toInt() + 1
                 ),
             )
             withContext(Dispatchers.Main) { completed(condition) }
         }
    }

    fun createTextCondition(context: Context, completed: (ScreenCondition.Text) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val condition = editionRepository.editedItemsBuilder.createNewTextCondition(context)
            withContext(Dispatchers.Main) { completed(condition) }
        }
    }

    fun createNumberCondition(context: Context, completed: (ScreenCondition.Number) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val condition = editionRepository.editedItemsBuilder.createNewNumberCondition(context)
            withContext(Dispatchers.Main) { completed(condition) }
        }
    }
}

private fun ScreenCondition.Color.toColorItemDescription(): ColorConditionDescription =
    ColorConditionDescription(
        conditionColor = color,
        conditionPosition = PointF(detectionArea.left.toFloat(), detectionArea.top.toFloat()),
    )

private fun ScreenCondition.Image.toImageItemDescription(screenArea: Point, bitmap: Bitmap?): ImageConditionDescription =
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
                WHOLE_SCREEN -> Rect(0, 0, screenArea.x, screenArea.y)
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
