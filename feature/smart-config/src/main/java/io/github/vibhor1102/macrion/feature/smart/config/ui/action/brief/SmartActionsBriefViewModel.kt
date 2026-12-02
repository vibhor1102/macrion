/*
 * Copyright (C) 2024 Kevin Buzeau
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.brief

import android.content.Context
import io.github.vibhor1102.macrion.core.base.gesture.MAX_TOUCH_STROKES
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.gesture.SwipePoint
import androidx.core.graphics.toPoint
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.BriefActionPreview
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.ItemBrief
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.BriefHandleKind
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.BriefHandleMove
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.state.TutorialState
import io.github.vibhor1102.macrion.core.ui.views.itembrief.ItemBriefDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SplitDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.data.ScenarioEditor
import io.github.vibhor1102.macrion.feature.smart.config.domain.EditionRepository
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.availability.IsActionCopyAvailableUseCase
import io.github.vibhor1102.macrion.feature.smart.config.ui.action.selection.ActionTypeChoice
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.action.toUiAction

import dagger.hilt.android.qualifiers.ApplicationContext

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

import javax.inject.Inject


class SmartActionsBriefViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    isActionCopyAvailableUseCase: IsActionCopyAvailableUseCase,
    bitmapRepository: BitmapRepository,
    private val editionRepository: EditionRepository,
    private val smartProcessingRepository: SmartProcessingRepository,
    tutorialRepository: TutorialRepository,
    private val displayConfigManager: DisplayConfigManager,
) : ViewModel(), ActionConfigurator {

    private var actionTestJob: Job? = null
    private var actionTestGeneration = 0
    private val actionTestPending = MutableStateFlow(false)

    internal class GestureCapture(val draft: ScenarioEditor.EventDraft)
    private var activeGestureCapture: GestureCapture? = null
    internal val currentEventDraft: ScenarioEditor.EventDraft? get() = editionRepository.currentEventDraft

    private val previews = SmartActionPreviews(context, bitmapRepository)
    private val editedEvent: Flow<Event?> = editionRepository.editionState.editedEventState.map { it.value }

    private val briefVisualizationState: MutableStateFlow<BriefVisualizationState> =
        MutableStateFlow(BriefVisualizationState(0, false, true))

    private val initialCanCompareActionPreviews =
        previews.hasMultipleSpatialPreviews(editionRepository.editionState.getEditedEvent()?.actions.orEmpty())

    /** Multiple cards with fixed screen positions are needed for a comparison preview. */
    val canCompareActionPreviews: StateFlow<Boolean> = editedEvent
        .map { previews.hasMultipleSpatialPreviews(it?.actions.orEmpty()) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, initialCanCompareActionPreviews)

    val showAllActionPreviews: StateFlow<Boolean> = combine(
        briefVisualizationState, canCompareActionPreviews,
    ) { state, canCompare -> state.showAllPreviews && canCompare }
        .stateIn(viewModelScope, SharingStarted.Eagerly, initialCanCompareActionPreviews)

    val isGestureCaptureStarted: StateFlow<Boolean> = briefVisualizationState
        .map { it.gestureCaptureStarted }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val actionBriefList: Flow<List<ItemBrief>> = editedEvent.map { event ->
        event?.actions.orEmpty().map { action ->
            ItemBrief(action.id, action.toUiAction(context, event))
        }
    }

    val isTestingAction: Flow<Boolean> = combine(
        smartProcessingRepository.detectionState, actionTestPending,
    ) { state, pending -> pending || state == DetectionState.DETECTING }
        .distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    val actionVisualization: Flow<BriefActionPreview?> =
        combine(briefVisualizationState, editedEvent) { state, event -> state to event }
            .transformLatest { (state, event) ->
                // Starting a recording cancels a preview that is still loading its bitmap.
                if (state.gestureCaptureStarted) return@transformLatest
                emit(event?.let { previews.render(it, state.focusedIndex, state.showAllPreviews) })
            }

    val canCopyActions: Flow<Boolean> = isActionCopyAvailableUseCase()

    val actionTypeChoices: StateFlow<List<ActionTypeChoice>> =
        canCopyActions.map { canCopy ->
            buildList {
                if (canCopy) add(ActionTypeChoice.Copy)
                add(ActionTypeChoice.Click)
                add(ActionTypeChoice.Swipe)
                add(ActionTypeChoice.Zoom)
                add(ActionTypeChoice.Pause)
                add(ActionTypeChoice.SetText)
                add(ActionTypeChoice.System)
                add(ActionTypeChoice.ChangeCounter)
                add(ActionTypeChoice.ExternalAction)
                add(ActionTypeChoice.ToggleEvent)
                add(ActionTypeChoice.Notification)
                add(ActionTypeChoice.PlaySound)
                add(ActionTypeChoice.CaptureScreenshot)
                add(ActionTypeChoice.Intent)
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val isTutorialModeEnabled: Flow<Boolean> =
        tutorialRepository.tutorialState.map { it is TutorialState.Started }

    internal fun startGestureCaptureState(): GestureCapture? {
        if (activeGestureCapture != null) return null
        val draft = currentEventDraft ?: return null
        val capture = GestureCapture(draft)
        activeGestureCapture = capture
        briefVisualizationState.value = briefVisualizationState.value
            .copy(gestureCaptureStarted = true)
        return capture
    }

    internal fun endGestureCaptureState(capture: GestureCapture, context: Context, gesture: ItemBriefDescription?) {
        if (activeGestureCapture !== capture) return
        cancelGestureCaptureState()
        if (currentEventDraft !== capture.draft) return
        val action = gesture?.toAction(context) ?: return
        editionRepository.apply {
            startActionEdition(action)
            upsertEditedAction()
        }
    }

    fun cancelGestureCaptureState() {
        activeGestureCapture = null
        briefVisualizationState.value = briefVisualizationState.value
            .copy(gestureCaptureStarted = false)
    }

    fun setFocusedActionIndex(index: Int) {
        briefVisualizationState.update { it.copy(focusedIndex = index) }
    }

    fun toggleShowAllActionPreviews() {
        if (!canCompareActionPreviews.value) return
        briefVisualizationState.update { state ->
            state.copy(showAllPreviews = !state.showAllPreviews)
        }
    }

    override fun getActionTypeChoices(): List<ActionTypeChoice> =
        actionTypeChoices.value

    override fun createAction(context: Context, choice: ActionTypeChoice): Action = when (choice) {
        ActionTypeChoice.Click -> editionRepository.editedItemsBuilder.createNewClick(context)
        ActionTypeChoice.Swipe -> editionRepository.editedItemsBuilder.createNewSwipe(context)
        ActionTypeChoice.Zoom -> editionRepository.editedItemsBuilder.createNewZoomInOut(context)
        ActionTypeChoice.Pause -> editionRepository.editedItemsBuilder.createNewPause(context)
        ActionTypeChoice.Intent -> editionRepository.editedItemsBuilder.createNewIntent(context)
        ActionTypeChoice.ToggleEvent -> editionRepository.editedItemsBuilder.createNewToggleEvent(context)
        ActionTypeChoice.ChangeCounter -> editionRepository.editedItemsBuilder.createNewChangeCounter(context)
        ActionTypeChoice.ExternalAction -> editionRepository.editedItemsBuilder.createNewExternalAction(context)
        ActionTypeChoice.Notification -> editionRepository.editedItemsBuilder.createNewNotification(context)
        ActionTypeChoice.System -> editionRepository.editedItemsBuilder.createNewSystemAction(context)
        ActionTypeChoice.SetText -> editionRepository.editedItemsBuilder.createNewSetText(context)
        ActionTypeChoice.PlaySound -> editionRepository.editedItemsBuilder.createNewPlaySound(context)
        ActionTypeChoice.CaptureScreenshot -> editionRepository.editedItemsBuilder.createNewCaptureScreenshot(context)
        ActionTypeChoice.Copy -> throw IllegalArgumentException("Unsupported action type for creation $choice")
    }

    override fun startActionEdition(action: Action) {
        editionRepository.startActionEdition(action)
    }

    override fun startSubActionEdition(parent: SplitAction, subIndex: Int) {
        editionRepository.startSubActionEdition(parent, subIndex)
    }

    override fun upsertEditedAction() {
        editionRepository.upsertEditedAction()
    }

    override fun removeEditedAction() {
        editionRepository.deleteEditedAction()
    }

    override fun dismissEditedAction() {
        editionRepository.stopActionEdition()
    }

    fun playAction(context: Context, target: Action) {
        val draft = currentEventDraft ?: return
        val state = editionRepository.editionState
        val scenario = state.getScenario() ?: return
        if (findCurrentAction(target) == null) return

        actionTestJob?.cancel()
        val generation = ++actionTestGeneration
        actionTestPending.value = true
        actionTestJob = viewModelScope.launch {
            try {
                delay(500)
                if (currentEventDraft !== draft) return@launch
                val action = findCurrentAction(target) ?: return@launch
                smartProcessingRepository.tryAction(context, scenario, action)
            } finally {
                if (actionTestGeneration == generation) actionTestPending.value = false
            }
        }
    }

    fun stopAction(): Boolean {
        val pending = actionTestJob?.isActive == true
        actionTestJob?.cancel()
        actionTestJob = null
        actionTestGeneration++
        actionTestPending.value = false
        val detecting = smartProcessingRepository.isDetectionActive()
        if (detecting) smartProcessingRepository.stopDetection()
        return pending || detecting
    }

    internal fun updateActionOrder(draft: ScenarioEditor.EventDraft, order: List<Identifier>) =
        editionRepository.reorderActions(draft, order)

    private fun findCurrentAction(target: Action): Action? {
        val state = editionRepository.editionState
        if (state.getEditedEvent()?.id != target.eventId) return null
        return state.getEditedEventActions<Action>()?.firstOrNull { it.id == target.id }
    }

    fun deleteAction(target: Action) {
        val action = findCurrentAction(target) ?: return

        editionRepository.apply {
            startActionEdition(action)
            deleteEditedAction()
        }
    }

    /** Apply one position edit to the current event draft; return its guarded undo operation. */
    fun moveHandle(move: BriefHandleMove): (() -> Boolean)? {
        val draft = currentEventDraft ?: return null
        val actions = editionRepository.editionState.getEditedEventActions<Action>() ?: return null
        val before = actions.firstOrNull { it.id == move.actionId } ?: return null
        val bounds = displayConfigManager.displayConfig.sizePx
        if (!move.newPosition.x.isFinite() || !move.newPosition.y.isFinite() ||
            move.newPosition.x !in 0f..bounds.x.toFloat() ||
            move.newPosition.y !in 0f..bounds.y.toFloat()
        ) return null
        val after = before.withMovedHandle(move) ?: return null
        if (after == before) return null
        editionRepository.startActionEdition(before)
        editionRepository.updateEditedAction(after)
        editionRepository.upsertEditedAction()
        return {
            val current = editionRepository.editionState.getEditedEventActions<Action>()
                ?.firstOrNull { it.id == move.actionId }
            if (currentEventDraft !== draft || current != after) false
            else {
                editionRepository.startActionEdition(current)
                editionRepository.updateEditedAction(before)
                editionRepository.upsertEditedAction()
                true
            }
        }
    }

    private fun Action.withMovedHandle(move: BriefHandleMove): Action? {
        fun moveTouch(action: Action): Action? {
            return when (action) {
                is Click -> {
                    if (move.handle.kind != BriefHandleKind.CLICK ||
                        action.positionType != Click.PositionType.USER_SELECTED ||
                        action.position != move.handle.position.toPoint()
                    ) null else action.copy(position = move.newPosition.toPoint())
                }
                is Swipe -> {
                    val index = move.handle.nodeIndex ?: return null
                    val lastIndex = action.path?.nodes?.lastIndex ?: 1
                    if (index !in 0..lastIndex) return null
                    val old = action.path?.nodes?.get(index)?.position
                        ?: when (index) {
                            0 -> action.from?.let(::SwipePoint)
                            1 -> action.to?.let(::SwipePoint)
                            else -> null
                        }
                    if (old != SwipePoint(move.handle.position)) return null
                    val path = action.path?.moveNode(index, SwipePoint(move.newPosition))
                    if (path != null && !path.isValid()) return null
                    action.copy(
                        from = if (index == 0) move.newPosition.toPoint() else action.from,
                        to = if (index == lastIndex) move.newPosition.toPoint() else action.to,
                        path = path,
                    )
                }
                else -> null
            }
        }
        return if (this is SplitAction) {
            val strokeId = move.strokeId ?: return null
            val index = subActions.indexOfFirst { it.id == strokeId }
            val child = subActions.getOrNull(index) ?: return null
            val changed = moveTouch(child) ?: return null
            copy(subActions = subActions.toMutableList().apply { set(index, changed) })
        } else if (move.strokeId == null) moveTouch(this) else null
    }

    override fun isExistingTopLevelAction(action: Action): Boolean =
        editionRepository.editionState.getEditedEventActions<Action>()?.any { it.id == action.id } == true

    override fun combinableActions(source: Action): List<Action> {
        val currentCount = (source as? SplitAction)?.subActions?.size ?: 1
        return editionRepository.editionState.getEditedEventActions<Action>().orEmpty()
            .filter { other ->
                other.id != source.id && (other is Click || other is Swipe || other is SplitAction) &&
                    currentCount + ((other as? SplitAction)?.subActions?.size ?: 1) <= MAX_TOUCH_STROKES
            }
    }

    override fun combineWithNewClick(source: Action): SplitAction? =
        editionRepository.combineActionWithNew(source, editionRepository.editedItemsBuilder.createNewClick(context))

    override fun combineWithNewSwipe(source: Action): SplitAction? {
        val newSwipe = editionRepository.editedItemsBuilder.createNewSwipe(context)
        return editionRepository.combineActionWithNew(source, newSwipe)
    }

    override fun combineActions(source: Action, other: Action): SplitAction? {
        return editionRepository.combineActions(source, other)
    }

    fun unsplitAction(splitAction: SplitAction) {
        editionRepository.unsplitAction(splitAction)
    }

    private fun ItemBriefDescription.toAction(context: Context): Action? =
        when (this) {
            is ClickDescription -> editionRepository.editedItemsBuilder.createNewClick(context)
                .copy(
                    position = position?.toPoint(),
                    pressDuration = pressDurationMs,
                    positionType = Click.PositionType.USER_SELECTED,
                )

            is SwipeDescription -> editionRepository.editedItemsBuilder.createNewSwipe(context)
                .copy(
                    from = from?.toPoint(),
                    to = to?.toPoint(),
                    path = path,
                    swipeDuration = swipeDurationMs,
                )

            is SplitDescription -> {
                val subActions = subDescriptions.mapIndexedNotNull { index, desc ->
                    when (desc) {
                        is ClickDescription -> editionRepository.editedItemsBuilder.createNewClick(context)
                            .copy(
                                position = desc.position?.toPoint(),
                                pressDuration = desc.pressDurationMs,
                                waitBeforeMs = desc.startOffsetMs,
                                positionType = Click.PositionType.USER_SELECTED,
                                priority = index,
                            )
                        is SwipeDescription -> editionRepository.editedItemsBuilder.createNewSwipe(context)
                            .copy(
                                from = desc.from?.toPoint(),
                                to = desc.to?.toPoint(),
                                path = desc.path,
                                swipeDuration = desc.swipeDurationMs,
                                waitBeforeMs = desc.startOffsetMs,
                                priority = index,
                            )
                        else -> null
                    }
                }
                if (subActions.isEmpty()) null
                else SplitAction(
                    id = editionRepository.editedItemsBuilder.actionsIdCreator.generateNewIdentifier(),
                    eventId = subActions.firstOrNull()?.eventId ?: editionRepository.editedItemsBuilder.actionsIdCreator.generateNewIdentifier(),
                    name = context.getString(R.string.action_type_zoom),
                    priority = 0,
                    subActions = subActions,
                )
            }

            else -> null
        }

}

private data class BriefVisualizationState(
    val focusedIndex: Int,
    val gestureCaptureStarted: Boolean,
    val showAllPreviews: Boolean,
)
