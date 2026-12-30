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
package io.github.vibhor1102.macrion.feature.smart.config.data

import io.github.vibhor1102.macrion.core.base.gesture.MAX_TOUCH_STROKES
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.intent.IntentExtra
import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.isValidForEvent
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.feature.smart.config.data.base.ListEditor

import kotlinx.coroutines.flow.StateFlow

internal class ActionsEditor<Parent>(
    onListUpdated: (List<Action>) -> Unit,
    parentItem: StateFlow<Parent?>,
): ListEditor<Action, Parent>(
    onListUpdated,
    parentItem = parentItem,
    withPriority = { action, index -> if (action.priority == index) action else action.copyBase(priority = index) },
    parentAffectsValidity = ::actionValidityParentChanged,
) {

    private var subActionEdition: SubActionEdition? = null
    private var pendingCombination: PendingCombination? = null

    val intentExtraEditor: ListEditor<IntentExtra<out Any>, Action> = ListEditor(
        onListUpdated = ::onEditedActionIntentExtraUpdated,
        canBeEmpty = true,
        parentItem = editedItem,
        parentAffectsValidity = { _, _ -> false },
    )

    fun startSubActionEdition(parent: SplitAction, subIndex: Int): Action? {
        if (subActionEdition != null) return null
        val currentParent = editedItem.value as? SplitAction ?: return null
        if (currentParent.id != parent.id || currentParent.eventId != parent.eventId) return null
        val childId = parent.subActions.getOrNull(subIndex)?.id ?: return null
        val currentIndex = if (currentParent.subActions.getOrNull(subIndex)?.id == childId) subIndex
            else currentParent.subActions.indexOfFirst { it.id == childId }
        val subAction = currentParent.subActions.getOrNull(currentIndex) ?: return null
        if (subAction is SplitAction) return null
        val reference = referenceEditedItem.value ?: return null
        subActionEdition = SubActionEdition(currentParent, reference, currentIndex)
        restoreItemEdition(subAction, subAction)
        return subAction
    }

    override fun startItemEdition(item: Action) {
        // The UI opens the parent after creating a pending combination.
        val currentDraft = editedItem.value
        val currentReference = referenceEditedItem.value
        val preservedPending =
            if (pendingCombination != null && currentDraft?.id == item.id && currentReference != null) {
                currentReference to currentDraft
            } else {
                prepareTopLevelEdition(combination = null)
                null
            }
        super.startItemEdition(preservedPending?.second ?: item)
        if (preservedPending != null) {
            restoreItemEdition(preservedPending.first, preservedPending.second)
            return
        }
        startIntentExtrasIfNeeded()
    }

    private fun startTopLevelEdition(item: Action, combination: PendingCombination) {
        prepareTopLevelEdition(combination)
        super.startItemEdition(item)
        startIntentExtrasIfNeeded()
    }

    private fun prepareTopLevelEdition(combination: PendingCombination?) {
        pendingCombination = combination
        subActionEdition = null
        intentExtraEditor.stopEdition()
    }

    private fun startIntentExtrasIfNeeded() {
        (editedItem.value as? Intent)?.let { intent ->
            intentExtraEditor.startEdition(intent.extras.orEmpty())
        }
    }

    private fun returnToParent(edition: SubActionEdition, parent: SplitAction = edition.parent) {
        subActionEdition = null
        restoreItemEdition(edition.reference, parent)
    }

    override fun stopEdition() {
        subActionEdition = null
        pendingCombination = null
        super.stopEdition()
    }

    override fun stopItemEdition() {
        subActionEdition?.let {
            returnToParent(it)
            return
        }
        val sourceDraft = pendingCombination?.sourceDraft
        pendingCombination = null
        sourceDraft?.takeIf { (_, draft) -> editedList.value.orEmpty().any { it.id == draft.id } }
            ?.let { (reference, draft) ->
                restoreItemEdition(reference, draft)
                return
            }
        intentExtraEditor.stopEdition()
        super.stopItemEdition()
    }

    override fun upsertEditedItem() {
        subActionEdition?.let { edition ->
            val parent = edition.parent
            val child = editedItem.value ?: return
            val children = parent.subActions.toMutableList()
            children[edition.childIndex] = child
            returnToParent(edition, parent.copy(subActions = children))
            return
        }
        val combination = pendingCombination
        if (combination == null) {
            super.upsertEditedItem()
            return
        }
        val draft = editedItem.value ?: return
        val updated = combination.replaceSources(editedList.value.orEmpty(), draft)
        if (updated != null) {
            pendingCombination = null
            updateList(updated)
        }
        stopItemEdition()
    }

    override fun deleteEditedItem() {
        subActionEdition?.let { edition ->
            val parent = edition.parent
            // A child editor must never delete the whole gesture.
            val children = if (parent.subActions.size > 2) {
                parent.subActions.filterIndexed { index, _ -> index != edition.childIndex }
                    .mapIndexed { index, action -> action.copyBase(priority = index) }
            } else parent.subActions
            returnToParent(edition, parent.copy(subActions = children))
            return
        }
        if (pendingCombination != null) {
            stopItemEdition()
            return
        }
        super.deleteEditedItem()
    }

    fun addSubAction(newSubAction: Action): Identifier? {
        val current = editedItem.value as? SplitAction ?: return null
        if (current.subActions.size >= MAX_TOUCH_STROKES || (newSubAction !is Click && newSubAction !is Swipe)) return null
        val updatedSubActions = current.subActions + newSubAction.copyBase(priority = current.subActions.size)
        updateEditedItem(current.copy(subActions = updatedSubActions))
        return newSubAction.id
    }

    fun removeSubAction(subIndex: Int) {
        val current = editedItem.value as? SplitAction ?: return
        if (current.subActions.size <= 2) return
        val list = current.subActions.toMutableList()
        if (subIndex in list.indices) {
            list.removeAt(subIndex)
            val reindexed = list.mapIndexed { idx, act -> act.copyBase(priority = idx) }
            val updated = current.copy(subActions = reindexed)
            updateEditedItem(updated)
        }
    }

    fun unsplitAction(splitAction: SplitAction, idGenerator: () -> Identifier) {
        val currentList = editedList.value?.toMutableList() ?: return
        val index = currentList.indexOfFirst { it.id == splitAction.id }
        if (index == -1) return
        currentList.removeAt(index)
        val standaloneActions = splitAction.subActions.mapIndexed { i, sub ->
            sub.copyBase(
                id = idGenerator(),
                eventId = splitAction.eventId,
                name = sub.name ?: "Touch ${i + 1}",
                priority = index + i,
            )
        }
        currentList.addAll(index, standaloneActions)
        updateList(currentList)
        stopItemEdition()
    }

    fun combineActions(actionA: Action, actionB: Action, newId: Identifier, childId: () -> Identifier): SplitAction? {
        val currentList = editedList.value ?: return null
        val idxA = currentList.indexOfFirst { it.id == actionA.id }
        val idxB = currentList.indexOfFirst { it.id == actionB.id }
        if (idxA == -1 || idxB == -1 || idxA == idxB) return null
        val firstChildren = actionA.touchActions()
        val secondChildren = currentList[idxB].touchActions()
        if (firstChildren.isEmpty() || secondChildren.isEmpty()) return null
        val children = if (idxA < idxB) firstChildren + secondChildren else secondChildren + firstChildren
        if (children.size !in 2..MAX_TOUCH_STROKES) return null

        val insertIndex = minOf(idxA, idxB)

        val splitAction = SplitAction(
            id = newId,
            eventId = actionA.eventId,
            name = (actionA as? SplitAction)?.name ?: (currentList[idxB] as? SplitAction)?.name ?: "Multi-touch",
            priority = insertIndex,
            subActions = children.mapIndexed { index, child -> child.copyBase(id = childId(), priority = index) },
        )

        startTopLevelEdition(splitAction, PendingCombination(setOf(actionA.id, actionB.id), combinationSource(actionA)))
        return splitAction
    }

    fun combineActionWithNew(action: Action, newSubAction: Action, newId: Identifier, childId: () -> Identifier): SplitAction? {
        val index = editedList.value.orEmpty().indexOfFirst { it.id == action.id }
        if (index < 0) return null
        val existingChildren = action.touchActions()
        val newChildren = newSubAction.touchActions()
        if (existingChildren.isEmpty() || newChildren.isEmpty()) return null
        val children = existingChildren + newChildren
        if (children.size !in 2..MAX_TOUCH_STROKES) return null

        val splitAction = SplitAction(
            id = newId,
            eventId = action.eventId,
            name = (action as? SplitAction)?.name ?: "Multi-touch",
            priority = index,
            subActions = children.mapIndexed { index, child -> child.copyBase(id = childId(), priority = index) },
        )

        startTopLevelEdition(splitAction, PendingCombination(setOf(action.id), combinationSource(action)))
        return splitAction
    }

    override fun buildAllItemList(editedList: List<Action>?, editedItem: Action?): List<Action> {
        val draft = subActionEdition?.parent ?: editedItem
        val combination = pendingCombination
        if (combination != null && draft != null) {
            val source = editedList.orEmpty()
            return combination.replaceSources(source, draft) ?: source
        }
        return super.buildAllItemList(editedList, draft)
    }

    private fun Action.touchActions(): List<Action> = when (this) {
        is Click, is Swipe -> listOf(this)
        is SplitAction -> subActions
        else -> emptyList()
    }

    private fun combinationSource(source: Action): Pair<Action, Action>? {
        val draft = editedItem.value?.takeIf { it.id == source.id } ?: return null
        val reference = referenceEditedItem.value ?: return null
        return reference to draft
    }

    override fun itemCanBeSaved(item: Action?, parent: Parent?): Boolean =
        item?.isValidForEvent(parent as? Event) ?: false

    private fun onEditedActionIntentExtraUpdated(extras: List<IntentExtra<out Any>>) {
        val action = editedItem.value
        if (action == null || action !is Intent) return

        updateEditedItem(action.copy(extras = extras))
    }

    private data class SubActionEdition(val parent: SplitAction, val reference: Action, val childIndex: Int)

    private data class PendingCombination(
        val sourceIds: Set<Identifier>,
        val sourceDraft: Pair<Action, Action>?,
    ) {
        fun replaceSources(actions: List<Action>, draft: Action): List<Action>? {
            if (!sourceIds.all { id -> actions.any { it.id == id } }) return null

            val firstIndex = actions.indexOfFirst { it.id in sourceIds }
            return actions.filterNot { it.id in sourceIds }.toMutableList().apply {
                add(firstIndex, draft)
            }
        }
    }
}

private fun <Parent> actionValidityParentChanged(oldParent: Parent?, newParent: Parent?): Boolean {
    if (oldParent === newParent) return false
    val oldEvent = oldParent as? Event
    val newEvent = newParent as? Event
    if (oldEvent == null || newEvent == null) return oldEvent !== newEvent
    if (oldEvent::class != newEvent::class) return true
    if (oldEvent.conditionOperator != newEvent.conditionOperator) return true
    if (oldEvent is ScreenEvent && newEvent is ScreenEvent) {
        val oldConds = oldEvent.conditions
        val newConds = newEvent.conditions
        if (oldConds.size != newConds.size) return true
        for (i in oldConds.indices) {
            val oldCond = oldConds[i]
            val newCond = newConds[i]
            if (oldCond.id != newCond.id || oldCond.shouldBeDetected != newCond.shouldBeDetected) return true
        }
    }
    return false
}
