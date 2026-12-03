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
package io.github.vibhor1102.macrion.feature.dumb.config.domain

import android.util.Log

import io.github.vibhor1102.macrion.core.base.gesture.MAX_TOUCH_STROKES
import io.github.vibhor1102.macrion.core.base.extensions.reorderedByIds
import io.github.vibhor1102.macrion.core.base.extensions.retryFailedRead
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

import javax.inject.Inject
import javax.inject.Singleton

@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class DumbEditionRepository @Inject constructor(
    private val dumbRepository: IDumbRepository,
) {

    private val draftOperationMutex = Mutex()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _editedDumbScenario: MutableStateFlow<DumbScenario?> = MutableStateFlow(null)
    val editedDumbScenario: StateFlow<DumbScenario?> = _editedDumbScenario
    internal class Draft
    internal var currentDraft: Draft? = null
        private set

    internal data class ActionsForCopy(val scenarioId: Identifier, val actions: List<DumbAction>)

    internal val actionsToCopy: Flow<ActionsForCopy?> = editedDumbScenario
        .map { it?.id }
        .distinctUntilChanged()
        .flatMapLatest { scenarioId ->
            if (scenarioId == null) return@flatMapLatest flowOf(null)

            val savedActions = flow { emitAll(dumbRepository.getAllDumbActionsFlowExcept(scenarioId.databaseId)) }
                .retryFailedRead { error -> Log.w(TAG, "Could not load Simple actions for copying", error) }
            combine(editedDumbScenario, savedActions) { draft, saved ->
                if (draft?.id == scenarioId) ActionsForCopy(scenarioId, draft.dumbActions + saved.orEmpty())
                else null
            }
        }

    val canCopyAction: Flow<Boolean> = editedDumbScenario
        .map { draft -> draft?.let { it.id.databaseId to it.dumbActions.isNotEmpty() } }
        .distinctUntilChanged()
        .flatMapLatest { draft ->
            if (draft == null) return@flatMapLatest flowOf(false)
            val (scenarioId, hasDraftActions) = draft
            if (hasDraftActions) flowOf(true)
            else flow { emitAll(dumbRepository.observeHasActionsInOtherScenarios(scenarioId)) }
                .retryFailedRead { error -> Log.w(TAG, "Could not check Simple actions for copying", error) }
                .map { it == true }
                .onStart { emit(false) }
        }.distinctUntilChanged()

    /** Tells if the editions made on the scenario are synchronized with the database values. */
    val isEditionSynchronized: Flow<Boolean> = editedDumbScenario.map { it == null }

    val dumbActionBuilder: EditedDumbActionsBuilder = EditedDumbActionsBuilder()

    /** Load a draft only while its toolbar still owns the request. */
    suspend fun startEdition(
        scenarioId: Long,
        isStillRequested: () -> Boolean = { true },
    ): Boolean = draftOperationMutex.withLock {
        if (!isStillRequested()) return@withLock false
        if (_editedDumbScenario.value?.id?.databaseId == scenarioId) return@withLock true

        val scenario = try {
            dumbRepository.getDumbScenario(scenarioId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Could not read Simple scenario $scenarioId", error)
            return@withLock false
        } ?: run {
            Log.e(TAG, "Can't start edition, dumb scenario $scenarioId not found")
            return@withLock false
        }
        currentCoroutineContext().ensureActive()
        if (!isStillRequested()) return@withLock false

        Log.d(TAG, "Start edition of dumb scenario $scenarioId")
        dumbActionBuilder.startEdition(scenario.id)
        currentDraft = Draft()
        _editedDumbScenario.value = scenario
        true
    }

    suspend fun saveEditions() = draftOperationMutex.withLock {
        val scenarioToSave = _editedDumbScenario.value ?: return@withLock

        // Finish an accepted save even when the toolbar closes during the Room write.
        withContext(NonCancellable) {
            Log.d(TAG, "Save editions")
            dumbRepository.updateDumbScenario(scenarioToSave)
            closeDraft()
        }
    }

    suspend fun stopEdition() = draftOperationMutex.withLock { closeDraft() }

    /** Queue discard before another toolbar opens an editor, even during a save. */
    internal fun closeOnToolbarDestroyed() {
        cleanupScope.launch(start = CoroutineStart.UNDISPATCHED) { stopEdition() }
    }

    private fun closeDraft() {
        Log.d(TAG, "Stop editions")
        currentDraft = null
        _editedDumbScenario.value = null
        dumbActionBuilder.clearState()
    }

    fun updateDumbScenario(dumbScenario: DumbScenario) {
        if (draftFor(dumbScenario.id) == null) return
        Log.d(TAG, "Updating dumb scenario with $dumbScenario")
        _editedDumbScenario.value = dumbScenario
    }

    fun addNewDumbAction(dumbAction: DumbAction, insertionIndex: Int? = null) {
        val editedScenario = draftFor(dumbAction.scenarioId) ?: return

        Log.d(TAG, "Add dumb action to edited scenario $dumbAction at position $insertionIndex")
        val previousActions = editedScenario.dumbActions
        _editedDumbScenario.value = editedScenario.copy(
            dumbActions = previousActions.toMutableList().apply {
                if (insertionIndex == null || insertionIndex == (previousActions.lastIndex + 1)) {
                    add(dumbAction.withPriority(previousActions.lastIndex + 1))
                    return@apply
                }

                if (insertionIndex !in editedScenario.dumbActions.indices) {
                    Log.w(TAG, "Invalid insertion index $insertionIndex")
                    return@apply
                }

                add(insertionIndex, dumbAction.withPriority(insertionIndex))
                updatePriorities((insertionIndex + 1)..lastIndex)
            }
        )
    }

    fun updateDumbAction(dumbAction: DumbAction) {
        val editedScenario = draftFor(dumbAction.scenarioId) ?: return
        val actionIndex = editedScenario.dumbActions.indexOfFirst { it.id == dumbAction.id }
        if (actionIndex == -1) {
            Log.w(TAG, "Can't update action, it is not in the edited scenario.")
            return
        }

        _editedDumbScenario.value = editedScenario.copy(
            dumbActions = editedScenario.dumbActions.toMutableList().apply {
                set(actionIndex, dumbAction.withPriority(get(actionIndex).priority))
            }
        )
    }

    fun deleteDumbAction(dumbAction: DumbAction) {
        val editedScenario = draftFor(dumbAction.scenarioId) ?: return
        val deleteIndex = editedScenario.dumbActions.indexOfFirst { it.id == dumbAction.id }
        if (deleteIndex < 0) return

        Log.d(TAG, "Delete dumb action from edited scenario $dumbAction at $deleteIndex")
        _editedDumbScenario.value = editedScenario.copy(
            dumbActions = editedScenario.dumbActions.toMutableList().apply {
                removeAt(deleteIndex)

                // Update priority for actions after the deleted one
                if (deleteIndex > lastIndex) return@apply
                updatePriorities(deleteIndex..lastIndex)
            }
        )
    }

    internal fun reorderDumbActions(draft: Draft, order: List<Identifier>) {
        if (currentDraft !== draft) return
        val editedScenario = _editedDumbScenario.value ?: return
        val dumbActions = editedScenario.dumbActions.reorderedByIds(order) ?: return
        updateDumbActions(dumbActions)
    }

    private fun updateDumbActions(dumbActions: List<DumbAction>) {
        val editedScenario = _editedDumbScenario.value ?: return

        Log.d(TAG, "Updating dumb action list with $dumbActions")
        _editedDumbScenario.value = editedScenario.copy(
            dumbActions = dumbActions.toMutableList().apply {
                updatePriorities()
            }
        )
    }

    fun unsplitAction(splitAction: DumbAction.DumbSplitAction) {
        val editedScenario = draftFor(splitAction.scenarioId) ?: return
        val currentActions = editedScenario.dumbActions.toMutableList()
        val index = currentActions.indexOfFirst { it.id == splitAction.id }
        if (index == -1) return
        currentActions.removeAt(index)
        val standaloneActions = splitAction.subActions.mapIndexed { i, sub ->
            when (sub) {
                is DumbAction.DumbSwipe -> sub.copy(
                    id = dumbActionBuilder.generateNewIdentifier(),
                    scenarioId = editedScenario.id,
                    name = sub.name.ifBlank { "Swipe ${i + 1}" },
                    priority = index + i,
                )
                is DumbAction.DumbClick -> sub.copy(
                    id = dumbActionBuilder.generateNewIdentifier(),
                    scenarioId = editedScenario.id,
                    name = sub.name.ifBlank { "Click ${i + 1}" },
                    priority = index + i,
                )
                is DumbAction.DumbPause -> sub.copy(
                    id = dumbActionBuilder.generateNewIdentifier(),
                    scenarioId = editedScenario.id,
                    priority = index + i,
                )
                is DumbAction.DumbSplitAction -> sub.copy(
                    id = dumbActionBuilder.generateNewIdentifier(),
                    scenarioId = editedScenario.id,
                    priority = index + i,
                )
            }
        }
        currentActions.addAll(index, standaloneActions)
        updateDumbActions(currentActions)
    }

    /** Apply a combination only after its parent editor is saved. */
    internal fun saveCombination(draft: Draft, split: DumbAction.DumbSplitAction, sourceIds: Set<Identifier>) {
        if (currentDraft !== draft) return
        val actions = draftFor(split.scenarioId)?.dumbActions ?: return
        val index = actions.indexOfFirst { it.id in sourceIds }
        if (index < 0 || !split.isValid()) return
        if (!actions.mapTo(mutableSetOf()) { it.id }.containsAll(sourceIds)) return
        val updated = actions.filterNot { it.id in sourceIds }.toMutableList()
        updated.add(index, split)
        updateDumbActions(updated)
    }

    fun combineActions(actionA: DumbAction, actionB: DumbAction): DumbAction.DumbSplitAction? {
        val editedScenario = draftFor(actionA.scenarioId) ?: return null
        if (actionB.scenarioId != editedScenario.id) return null
        val currentList = editedScenario.dumbActions
        val idxA = currentList.indexOfFirst { it.id == actionA.id }
        val idxB = currentList.indexOfFirst { it.id == actionB.id }
        if (idxA == -1 || idxB == -1 || idxA == idxB) return null
        val firstChildren = actionA.touchActions()
        val secondChildren = currentList[idxB].touchActions()
        if (firstChildren.isEmpty() || secondChildren.isEmpty()) return null
        val children = if (idxA < idxB) firstChildren + secondChildren else secondChildren + firstChildren
        val existingParent = (actionA as? DumbAction.DumbSplitAction) ?: (currentList[idxB] as? DumbAction.DumbSplitAction)
        return buildCombination(editedScenario.id, minOf(idxA, idxB), children, existingParent)
    }

    fun combineActionWithNew(action: DumbAction, newSubAction: DumbAction): DumbAction.DumbSplitAction? {
        val editedScenario = draftFor(action.scenarioId) ?: return null
        if (newSubAction.scenarioId != editedScenario.id) return null
        val index = editedScenario.dumbActions.indexOfFirst { it.id == action.id }
        if (index < 0) return null
        val existingChildren = action.touchActions()
        val newChildren = newSubAction.touchActions()
        if (existingChildren.isEmpty() || newChildren.isEmpty()) return null
        return buildCombination(
            editedScenario.id, index, existingChildren + newChildren, action as? DumbAction.DumbSplitAction,
        )
    }

    private fun buildCombination(
        scenarioId: Identifier,
        priority: Int,
        children: List<DumbAction>,
        existingParent: DumbAction.DumbSplitAction?,
    ): DumbAction.DumbSplitAction? {
        if (children.size !in 2..MAX_TOUCH_STROKES) return null
        return DumbAction.DumbSplitAction(
            id = dumbActionBuilder.generateNewIdentifier(),
            scenarioId = scenarioId,
            name = existingParent?.name ?: "Multi-touch",
            repeatCount = existingParent?.repeatCount ?: 1,
            isRepeatInfinite = existingParent?.isRepeatInfinite ?: false,
            repeatDelayMs = existingParent?.repeatDelayMs ?: 0L,
            waitBeforeMs = existingParent?.waitBeforeMs,
            waitAfterMs = existingParent?.waitAfterMs,
            priority = priority,
            subActions = children.mapIndexed { index, child ->
                dumbActionBuilder.createNewDumbActionFrom(child).withPriority(index)
            },
        )
    }

    private fun DumbAction.touchActions(): List<DumbAction> = when (this) {
        is DumbAction.DumbClick, is DumbAction.DumbSwipe -> listOf(this)
        is DumbAction.DumbSplitAction -> subActions
        else -> emptyList()
    }

    private fun draftFor(scenarioId: Identifier): DumbScenario? =
        _editedDumbScenario.value?.takeIf { it.id == scenarioId }

    private fun MutableList<DumbAction>.updatePriorities(range: IntRange = indices) {
        for (index in range) {
            Log.d(TAG, "Updating priority to $index for action ${get(index)}")
            set(index, get(index).withPriority(index))
        }
    }
}

/** Tag for logs */
private const val TAG = "DumbEditionRepository"
