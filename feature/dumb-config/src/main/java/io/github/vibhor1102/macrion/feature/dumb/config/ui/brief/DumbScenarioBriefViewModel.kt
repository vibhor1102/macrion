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
package io.github.vibhor1102.macrion.feature.dumb.config.ui.brief

import android.content.Context
import android.graphics.Point
import io.github.vibhor1102.macrion.core.base.gesture.MAX_TOUCH_STROKES
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.gesture.SwipePoint
import androidx.core.graphics.toPoint

import androidx.core.graphics.toPointF
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.Main

import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.BriefActionPreview
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.ItemBrief
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.BriefHandleKind
import io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief.BriefHandleMove
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.core.ui.views.itembrief.ItemBriefDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.PauseDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SplitDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription
import io.github.vibhor1102.macrion.feature.dumb.config.domain.DumbEditionRepository
import io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.copy.DumbActionDetails
import io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.copy.toDumbActionDetails

import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher

import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

import javax.inject.Inject


class DumbScenarioBriefViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    @param:Dispatcher(Main) private val mainDispatcher: CoroutineDispatcher,
    private val dumbEditionRepository: DumbEditionRepository,
    private val dumbEngine: DumbEngine,
) : ViewModel() {


    private var actionTestJob: Job? = null
    private var actionTestGeneration = 0L
    private var onActionTestCompleted: (() -> Unit)? = null
    internal class GestureCapture(val draft: DumbEditionRepository.Draft)
    private var activeGestureCapture: GestureCapture? = null
    internal val currentDraft: DumbEditionRepository.Draft? get() = dumbEditionRepository.currentDraft

    private val briefVisualizationState: MutableStateFlow<BriefVisualizationState> =
        MutableStateFlow(BriefVisualizationState(0, false))

    val isGestureCaptureStarted: StateFlow<Boolean> = briefVisualizationState
        .map { it.gestureCaptureStarted }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val dumbActionsBriefList: Flow<List<ItemBrief>> = dumbEditionRepository.editedDumbScenario
        .map { scenario ->
            scenario?.dumbActions?.map { dumbAction ->
                ItemBrief(
                    dumbAction.id ,
                    dumbAction.toDumbActionDetails(
                        context = context,
                        withPositions = false,
                    ),
                )
            }
        }
        .filterNotNull()

    fun combinableActionsFor(source: DumbAction): List<DumbActionDetails>? {
        val actions = dumbEditionRepository.editedDumbScenario.value?.dumbActions ?: return null
        if (actions.none { it.id == source.id }) return null
        val sourceCount = (source as? DumbAction.DumbSplitAction)?.subActions?.size ?: 1
        return actions.asSequence()
            .filter { it.id != source.id }
            .filter { it is DumbAction.DumbClick || it is DumbAction.DumbSwipe || it is DumbAction.DumbSplitAction }
            .filter { sourceCount + ((it as? DumbAction.DumbSplitAction)?.subActions?.size ?: 1) <= MAX_TOUCH_STROKES }
            .map { it.toDumbActionDetails(context, withPositions = false) }
            .toList()
    }

    private val focusedAction: Flow<Pair<DumbAction?, Boolean>> =
        combine(briefVisualizationState, dumbEditionRepository.editedDumbScenario) { visualizationState, scenario ->
            val filterUpdates = visualizationState.gestureCaptureStarted
            val actionList = scenario?.dumbActions ?: return@combine null to filterUpdates
            if (visualizationState.focusedIndex !in actionList.indices) return@combine null to filterUpdates
            actionList[visualizationState.focusedIndex] to filterUpdates
        }

    val dumbActionVisualization: Flow<BriefActionPreview?> = focusedAction
        .filter { !it.second }
        .map { (action, _) ->
            action?.let {
                BriefActionPreview(
                    description = it.toBriefDescription(),
                    actionId = it.id,
                    strokeIds = (it as? DumbAction.DumbSplitAction)?.subActions.orEmpty().map(DumbAction::id),
                )
            }
        }


    internal fun startGestureCaptureState(): GestureCapture? {
        if (activeGestureCapture != null) return null
        val draft = currentDraft ?: return null
        val capture = GestureCapture(draft)
        activeGestureCapture = capture
        briefVisualizationState.value = briefVisualizationState.value
            .copy(gestureCaptureStarted = true)
        return capture
    }

    internal fun endGestureCaptureState(capture: GestureCapture, context: Context, gesture: ItemBriefDescription?) {
        if (activeGestureCapture !== capture) return
        cancelGestureCaptureState()
        if (currentDraft !== capture.draft) return
        val action = gesture?.toDumbAction(context) ?: return
        dumbEditionRepository.addNewDumbAction(action)
    }

    fun cancelGestureCaptureState() {
        activeGestureCapture = null
        briefVisualizationState.value = briefVisualizationState.value
            .copy(gestureCaptureStarted = false)
    }

    fun setFocusedDumbActionIndex(index: Int) {
        briefVisualizationState.value = BriefVisualizationState(
            focusedIndex = index,
            gestureCaptureStarted = false,
        )
    }

    fun playAction(target: DumbAction, onCompleted: () -> Unit): Boolean {
        if (onActionTestCompleted != null || findCurrentAction(target) == null) return false

        val generation = ++actionTestGeneration
        onActionTestCompleted = onCompleted
        actionTestJob = viewModelScope.launch {
            delay(500)
            val action = findCurrentAction(target)
            val started = action != null && dumbEngine.tryDumbAction(action) {
                viewModelScope.launch(mainDispatcher) {
                    if (generation == actionTestGeneration) finishActionTest()
                }
            }
            if (!started && generation == actionTestGeneration) finishActionTest()
        }
        return true
    }

    private fun findCurrentAction(target: DumbAction): DumbAction? =
        dumbEditionRepository.editedDumbScenario.value
            ?.takeIf { it.id == target.scenarioId }
            ?.dumbActions?.firstOrNull { it.id == target.id }

    fun stopAction(): Boolean {
        if (onActionTestCompleted == null && !dumbEngine.isRunning.value) return false
        ++actionTestGeneration
        actionTestJob?.cancel()
        actionTestJob = null
        dumbEngine.stopDumbScenario()
        finishActionTest()
        return true
    }

    private fun finishActionTest() {
        val completed = onActionTestCompleted
        onActionTestCompleted = null
        actionTestJob = null
        completed?.invoke()
    }

    override fun onCleared() {
        if (onActionTestCompleted != null) stopAction()
        super.onCleared()
    }

    fun createNewDumbClick(context: Context, position: Point): DumbAction.DumbClick =
        dumbEditionRepository.dumbActionBuilder.createNewDumbClick(context, position)

    fun createNewDumbSwipe(context: Context, from: Point, to: Point): DumbAction.DumbSwipe =
        dumbEditionRepository.dumbActionBuilder.createNewDumbSwipe(context, from, to)

    fun createNewDumbPause(context: Context, ): DumbAction.DumbPause =
        dumbEditionRepository.dumbActionBuilder.createNewDumbPause(context)

    fun createNewDumbZoomInOut(context: Context): DumbAction.DumbSplitAction =
        dumbEditionRepository.dumbActionBuilder.createNewDumbZoomInOut(context)

    fun combineWithNewSwipe(action: DumbAction): DumbAction.DumbSplitAction? {
        val newSwipe = dumbEditionRepository.dumbActionBuilder.createNewDumbSwipe(
            context = context,
            from = Point(-1, -1),
            to = Point(-1, -1),
        ).copy(name = "Swipe 2")
        return dumbEditionRepository.combineActionWithNew(action, newSwipe)
    }

    fun saveCombination(split: DumbAction.DumbSplitAction, sourceIds: Set<Identifier>) =
        dumbEditionRepository.saveCombination(split, sourceIds)

    fun combineWithNewClick(action: DumbAction): DumbAction.DumbSplitAction? =
        dumbEditionRepository.combineActionWithNew(action,
            dumbEditionRepository.dumbActionBuilder.createNewDumbClick(context, Point(-1, -1)))

    fun combineActions(actionA: DumbAction, actionB: DumbAction): DumbAction.DumbSplitAction? =
        dumbEditionRepository.combineActions(actionA, actionB)

    fun unsplitAction(splitAction: DumbAction.DumbSplitAction) {
        dumbEditionRepository.unsplitAction(splitAction)
    }

    fun createDumbActionCopy(actionToCopy: DumbAction): DumbAction =
        dumbEditionRepository.dumbActionBuilder.createNewDumbActionFrom(actionToCopy)

    fun addNewDumbAction(dumbAction: DumbAction, index: Int) {
        dumbEditionRepository.addNewDumbAction(
            dumbAction = dumbAction,
            insertionIndex = index,
        )
    }

    fun updateDumbAction(dumbAction: DumbAction) {
        dumbEditionRepository.updateDumbAction(dumbAction)
    }

    fun moveHandle(move: BriefHandleMove): (() -> Boolean)? {
        val before = dumbEditionRepository.editedDumbScenario.value?.dumbActions
            ?.firstOrNull { it.id == move.actionId } ?: return null
        val after = before.withMovedHandle(move) ?: return null
        if (after == before) return null
        dumbEditionRepository.updateDumbAction(after)
        return {
            val current = dumbEditionRepository.editedDumbScenario.value?.dumbActions
                ?.firstOrNull { it.id == move.actionId }
            if (current != after) false
            else {
                dumbEditionRepository.updateDumbAction(before)
                true
            }
        }
    }

    private fun DumbAction.withMovedHandle(move: BriefHandleMove): DumbAction? {
        fun moveTouch(action: DumbAction): DumbAction? {
            return when (action) {
                is DumbAction.DumbClick -> {
                    if (move.handle.kind != BriefHandleKind.CLICK ||
                        action.position != move.handle.position.toPoint()
                    ) null else action.copy(position = move.newPosition.toPoint())
                }
                is DumbAction.DumbSwipe -> {
                    val index = move.handle.nodeIndex ?: return null
                    val lastIndex = action.path?.nodes?.lastIndex ?: 1
                    if (index !in 0..lastIndex) return null
                    val old = action.path?.nodes?.get(index)?.position
                        ?: when (index) {
                            0 -> SwipePoint(action.fromPosition)
                            1 -> SwipePoint(action.toPosition)
                            else -> null
                        }
                    if (old != SwipePoint(move.handle.position)) return null
                    val path = action.path?.moveNode(index, SwipePoint(move.newPosition))
                    if (path != null && !path.isValid()) return null
                    action.copy(
                        fromPosition = if (index == 0) move.newPosition.toPoint() else action.fromPosition,
                        toPosition = if (index == lastIndex) move.newPosition.toPoint() else action.toPosition,
                        path = path,
                    )
                }
                else -> null
            }
        }
        return if (this is DumbAction.DumbSplitAction) {
            val strokeId = move.strokeId ?: return null
            val index = subActions.indexOfFirst { it.id == strokeId }
            val child = subActions.getOrNull(index) ?: return null
            val changed = moveTouch(child) ?: return null
            copy(subActions = subActions.toMutableList().apply { set(index, changed) })
        } else if (move.strokeId == null) moveTouch(this) else null
    }

    internal fun updateDumbActionsOrder(draft: DumbEditionRepository.Draft, order: List<Identifier>) =
        dumbEditionRepository.reorderDumbActions(draft, order)

    fun deleteDumbAction(action: DumbAction) {
        dumbEditionRepository.deleteDumbAction(action)
    }

    private fun ItemBriefDescription.toDumbAction(context: Context): DumbAction? =
        when (this) {
            is ClickDescription -> createNewDumbClick(
                context = context,
                position = position?.toPoint() ?: Point(-1, -1),
            ).copy(pressDurationMs = pressDurationMs, waitBeforeMs = startOffsetMs,
                repeatCount = 1, isRepeatInfinite = false)

            is SwipeDescription -> createNewDumbSwipe(
                context = context,
                from = from?.toPoint() ?: Point(-1, -1),
                to = to?.toPoint() ?: Point(-1, -1),
            ).copy(swipeDurationMs = swipeDurationMs, waitBeforeMs = startOffsetMs, path = path,
                repeatCount = 1, isRepeatInfinite = false)

            is SplitDescription -> {
                val subDumbActions = subDescriptions.mapNotNull { it.toDumbAction(context) }
                if (subDumbActions.isNotEmpty()) {
                    dumbEditionRepository.dumbActionBuilder.createNewDumbZoomInOut(context).copy(
                        subActions = subDumbActions
                    )
                } else null
            }

            else -> null
        }

    private fun DumbAction.toBriefDescription(): ItemBriefDescription =
        when (this) {
            is DumbAction.DumbClick -> ClickDescription(
                position = position.toPointF(),
                pressDurationMs = pressDurationMs,
            )

            is DumbAction.DumbSwipe -> SwipeDescription(
                from = fromPosition.toPointF(),
                to = toPosition.toPointF(),
                swipeDurationMs = swipeDurationMs,
                path = path,
            )

            is DumbAction.DumbPause -> PauseDescription(
                pauseDurationMs = pauseDurationMs,
            )

            is DumbAction.DumbSplitAction -> SplitDescription(
                subDescriptions = subActions.map { child ->
                    when (val desc = child.toBriefDescription()) {
                        is SwipeDescription -> desc.copy(startOffsetMs = (child as DumbAction.DumbSwipe).waitBeforeMs ?: 0L)
                        is ClickDescription -> desc.copy(startOffsetMs = (child as DumbAction.DumbClick).waitBeforeMs ?: 0L)
                        else -> desc
                    }
                }
            )
        }
}

private data class BriefVisualizationState(
    val focusedIndex: Int,
    val gestureCaptureStarted: Boolean,
)
