/*
 * Copyright (C) 2023 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.config.data.base

import androidx.annotation.CallSuper

import io.github.vibhor1102.macrion.core.base.extensions.reorderedByIds
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.interfaces.Completable
import io.github.vibhor1102.macrion.core.base.interfaces.Identifiable
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.EditedElementState
import io.github.vibhor1102.macrion.feature.smart.config.domain.model.EditedListState

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine

internal open class ListEditor<Item , Parent>(
    private val onListUpdated: ((List<Item>) -> Unit)? = null,
    canBeEmpty: Boolean = false,
    parentItem: StateFlow<Parent?>,
    private val withPriority: (Item, Int) -> Item = { item, _ -> item },
    parentAffectsValidity: (Parent?, Parent?) -> Boolean = { old, new -> old != new },
) where Item: Identifiable, Item: Completable {

    private val incrementalListTracker = IncrementalListStateTracker<Item, Parent>(
        canBeEmpty = canBeEmpty,
        itemCanBeSaved = ::itemCanBeSaved,
        parentAffectsValidity = parentAffectsValidity,
    )
    private val incrementalItemTracker = IncrementalElementStateTracker<Item, Parent>(
        itemCanBeSaved = ::itemCanBeSaved,
    )

    private val referenceList: MutableStateFlow<List<Item>?> = MutableStateFlow(null)
    private val _editedList: MutableStateFlow<List<Item>?> = MutableStateFlow(null)
    val editedList: StateFlow<List<Item>?> = _editedList
    val listState: Flow<EditedListState<Item>> = combine(referenceList, _editedList, parentItem) { ref, edit, parent ->
        if (EditorReactiveOptimizations.incrementalEditorStateEnabled) {
            return@combine incrementalListTracker.compute(ref, edit, parent)
        }

        val hasChanged =
            if (ref == null || edit == null) false
            else ref != edit

        var canBeSaved = true
        val itemValidity: MutableList<Boolean> = ArrayList(edit?.size ?: 0)
        when {
            edit == null -> canBeSaved = false
            edit.isEmpty() -> canBeSaved = canBeEmpty
            else -> {
                edit.forEach { item ->
                    if (!itemCanBeSaved(item, parent)) {
                        canBeSaved = false
                        itemValidity.add(false)
                    } else {
                        itemValidity.add(true)
                    }
                }
            }
        }

        EditedListState(edit, itemValidity, hasChanged, canBeSaved)
    }

    protected val referenceEditedItem: MutableStateFlow<Item?> = MutableStateFlow(null)
    private val _editedItem: MutableStateFlow<Item?> = MutableStateFlow(null)
    val editedItem: StateFlow<Item?> = _editedItem
    val editedItemState: Flow<EditedElementState<Item>> = combine(referenceEditedItem, _editedItem, parentItem) { ref, edit, parent ->
        if (EditorReactiveOptimizations.incrementalEditorStateEnabled) {
            return@combine incrementalItemTracker.compute(ref, edit, parent)
        }

        val hasChanged =
            if (ref == null || edit == null) false
            else ref != edit

        val canBeSaved = itemCanBeSaved(edit, parent)

        EditedElementState(edit, hasChanged, canBeSaved)
    }

    val allEditedItems: Flow<List<Item>> =
        combine(editedList, editedItem, ::buildAllItemList)

    fun getAllEditedItems(): List<Item> =
        buildAllItemList(editedList.value, editedItem.value)

    fun startEdition(referenceItems: List<Item>) {
        referenceList.value = referenceItems
        _editedList.value = referenceItems.toList()
    }

    fun isItemEditionStarted(): Boolean =
        referenceEditedItem.value != null

    @CallSuper
    open fun startItemEdition(item: Item) {
        val currentList = _editedList.value ?: return
        val currentItem = currentList.find { it.id == item.id } ?: item

        referenceEditedItem.value = currentItem
        _editedItem.value = currentItem
    }

    /** Resume an editor draft without looking up IDs in the top-level list. */
    protected fun restoreItemEdition(reference: Item, draft: Item) {
        referenceEditedItem.value = reference
        _editedItem.value = draft
    }

    @CallSuper
    open fun stopItemEdition() {
        referenceEditedItem.value = null
        _editedItem.value = null
    }

    open fun stopEdition() {
        stopItemEdition()
        referenceList.value = null
        _editedList.value = null
    }

    fun updateEditedItem(item: Item) {
        if (_editedItem.value?.id != item.id) return
        _editedItem.value = item
    }

    /** Update/Insert a new item to the list. */
    open fun upsertEditedItem() {
        val newItem = _editedItem.value ?: return
        val newItems = _editedList.value?.toMutableList() ?: return
        val itemIndex = newItems.indexOfItem(newItem)

        if (itemIndex == -1) newItems.add(newItem)
        else newItems[itemIndex] = newItem

        updateList(newItems)
        stopItemEdition()
    }

    /** Delete a item from the scenario. */
    @CallSuper
    open fun deleteEditedItem() {
        val removedItem = _editedItem.value ?: return
        val newItems = _editedList.value?.toMutableList() ?: return
        val index = newItems.indexOfItem(removedItem)

        if (index == -1) {
            stopItemEdition()
            return
        }

        newItems.removeAt(index)
        updateList(newItems)
        stopItemEdition()
    }

    fun reorderItems(order: List<Identifier>) {
        val reordered = editedList.value?.reorderedByIds(order) ?: return
        updateList(reordered)
    }

    /** Replace the child list and normalize positions for items with priorities. */
    fun updateList(items: List<Item>?) {
        val list = items ?: return
        val newList = if (EditorReactiveOptimizations.incrementalEditorStateEnabled) {
            list.mapIndexedIfChanged { index, item -> withPriority(item, index) }
        } else {
            list.mapIndexed { index, item -> withPriority(item, index) }
        }

        _editedList.value = newList
        onListUpdated?.invoke(newList)
    }

    /** Replace existing items by ID while preserving list order and priority values. */
    fun replaceItems(updated: List<Item>) {
        if (updated.isEmpty()) return
        val current = _editedList.value ?: return
        if (EditorReactiveOptimizations.incrementalEditorStateEnabled && updated.size == 1) {
            val replacement = updated[0]
            val targetId = replacement.id
            var matchCount = 0
            var firstMatchIndex = -1
            for (i in current.indices) {
                if (current[i].id == targetId) {
                    matchCount++
                    if (firstMatchIndex < 0) firstMatchIndex = i
                }
            }
            if (matchCount == 0) return
            if (matchCount == 1) {
                val existing = current[firstMatchIndex]
                if (existing === replacement || existing == replacement) return
                val newList = ArrayList(current).apply { set(firstMatchIndex, replacement) }
                _editedList.value = newList
                onListUpdated?.invoke(newList)
                return
            }
            val newList = current.mapIndexedIfChanged { _, item -> if (item.id == targetId) replacement else item }
            if (newList === current || newList == current) return
            _editedList.value = newList
            onListUpdated?.invoke(newList)
            return
        }
        val byId = updated.associateBy { it.id }
        val newList = current.map { byId[it.id] ?: it }
        if (newList == current) return

        _editedList.value = newList
        onListUpdated?.invoke(newList)
    }

    open fun itemCanBeSaved(item: Item?, parent: Parent?): Boolean =
        item?.isComplete() ?: false

    private fun List<Item>.indexOfItem(item: Item): Int =
        indexOfFirst { it.id == item.id }

    protected open fun buildAllItemList(editedList: List<Item>?, editedItem: Item?): List<Item> {
        if (EditorReactiveOptimizations.incrementalEditorStateEnabled) {
            val items = editedList ?: emptyList()
            if (editedItem == null) return items
            var matchCount = 0
            var firstMatchIndex = -1
            var allMatchesIdentical = true
            for (i in items.indices) {
                val existing = items[i]
                if (existing.id == editedItem.id) {
                    matchCount++
                    if (firstMatchIndex < 0) firstMatchIndex = i
                    if (existing !== editedItem) allMatchesIdentical = false
                }
            }
            return when {
                matchCount == 0 -> ArrayList<Item>(items.size + 1).apply {
                    addAll(items)
                    add(editedItem)
                }
                allMatchesIdentical -> items
                matchCount == 1 -> ReplacingListView(items, firstMatchIndex, editedItem)
                else -> items.mapIndexedIfChanged { _, existing ->
                    if (existing.id == editedItem.id) editedItem else existing
                }
            }
        }
        return buildList {
            val items = editedList ?: emptyList()
            if (editedItem == null) {
                addAll(items)
            } else {
                var replaced = false
                for (item in items) {
                    if (item.id == editedItem.id) {
                        add(editedItem)
                        replaced = true
                    } else {
                        add(item)
                    }
                }
                if (!replaced) {
                    add(editedItem)
                }
            }
        }
    }
}
