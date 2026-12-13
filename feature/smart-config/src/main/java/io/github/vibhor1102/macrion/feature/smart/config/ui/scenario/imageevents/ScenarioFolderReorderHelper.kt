/*
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.imageevents

import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioFolder
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.event.UiImageEvent
import io.github.vibhor1102.macrion.core.ui.compose.toLazyListKey

/**
 * Items displayed in the scenario events list.
 */
sealed class ScenarioListItem {
    abstract val key: Any

    data class FolderHeader(
        val name: String,
        val totalCount: Int,
        val enabledCount: Int,
        val isExpanded: Boolean,
    ) : ScenarioListItem() {
        override val key: Any get() = "folder_header_$name"
    }

    data class FolderEndBoundary(
        val folderName: String,
    ) : ScenarioListItem() {
        override val key: Any get() = "folder_end_$folderName"
    }

    data class EventItem(
        val item: UiImageEvent,
        val folderName: String?,
    ) : ScenarioListItem() {
        override val key: Any get() = item.event.id.toLazyListKey()
    }
}

/**
 * Pure helper logic for managing folder-aware visible items, boundary rules,
 * drag-and-drop index movements, and reconstructing scenario events for persistence.
 */
object ScenarioFolderReorderHelper {

    /**
     * Builds the visible list of items from the source events and folder state.
     * Ungrouped events appear scattered wherever they are located in [events].
     * Events belonging to a folder appear grouped under their [ScenarioListItem.FolderHeader].
     * If expanded, their items are followed by a [ScenarioListItem.FolderEndBoundary].
     */
    fun buildVisibleItems(
        events: List<UiImageEvent>,
        folders: List<ScenarioFolder>,
        collapsedFolders: Set<String>,
    ): List<ScenarioListItem> {
        val byFolder = events.groupBy { it.folder?.trim()?.ifEmpty { null } }
        val firstIndices = mutableMapOf<String, Int>()
        events.forEachIndexed { index, event ->
            event.folder?.trim()?.takeIf { it.isNotEmpty() }?.let { firstIndices.putIfAbsent(it, index) }
        }
        // Old backups contain membership only. Infer missing headers without losing their order.
        val known = folders.map { it.name }.toSet()
        val orderedFolders = (folders + firstIndices.filterKeys { it !in known }
            .map { (name, index) -> ScenarioFolder(name, index) })
            .distinctBy { it.name }
            .sortedBy { it.eventIndex }
        val result = mutableListOf<ScenarioListItem>()
        var nextFolder = 0
        fun appendFoldersThrough(index: Int) {
            while (nextFolder < orderedFolders.size && orderedFolders[nextFolder].eventIndex <= index) {
                val folder = orderedFolders[nextFolder++]
                val members = byFolder[folder.name].orEmpty()
                val expanded = folder.name !in collapsedFolders
                result.add(ScenarioListItem.FolderHeader(
                    folder.name, members.size, members.count { it.event.enabledOnStart }, expanded,
                ))
                if (expanded) {
                    members.forEach { result.add(ScenarioListItem.EventItem(it, folder.name)) }
                    result.add(ScenarioListItem.FolderEndBoundary(folder.name))
                }
            }
        }
        events.forEachIndexed { index, event ->
            appendFoldersThrough(index)
            if (event.folder.isNullOrBlank()) result.add(ScenarioListItem.EventItem(event, null))
        }
        appendFoldersThrough(Int.MAX_VALUE)
        return result
    }

    /** Apply a drop only while its original visible structure still describes the draft. */
    internal fun applyLayout(
        original: List<ScenarioListItem>,
        moved: List<ScenarioListItem>,
        currentEvents: List<UiImageEvent>,
        currentFolders: List<ScenarioFolder>,
        collapsedFolders: Set<String>,
    ): ReorderedScenarioLayout? {
        val startingKeys = original.map { it.key }
        val currentKeys = buildVisibleItems(currentEvents, currentFolders, collapsedFolders).map { it.key }
        if (startingKeys != currentKeys) return null

        val movedKeys = moved.map { it.key }
        if (movedKeys.size != startingKeys.size || movedKeys.toSet() != startingKeys.toSet()) return null

        // Folder positions and priorities both count actual events, including hidden members.
        val events = ArrayList<ScreenEvent>(currentEvents.size)
        val folders = mutableListOf<ScenarioFolder>()
        val remaining = currentEvents.associateByTo(mutableMapOf()) { it.event.id }
        val members = currentEvents.groupBy { it.folder?.trim()?.ifEmpty { null } }
        var openFolder: String? = null

        fun append(item: UiImageEvent, folder: String?): Boolean {
            val event = remaining.remove(item.event.id)?.event ?: return false
            events.add(event.copy(folder = folder, priority = events.size))
            return true
        }

        for (row in moved) {
            when (row) {
                is ScenarioListItem.FolderHeader -> {
                    if (openFolder != null || row.isExpanded != (row.name !in collapsedFolders)) return null
                    folders.add(ScenarioFolder(row.name, events.size))
                    if (row.isExpanded) {
                        openFolder = row.name
                    } else {
                        for (member in members[row.name].orEmpty()) {
                            if (!append(member, row.name)) return null
                        }
                    }
                }
                is ScenarioListItem.FolderEndBoundary -> {
                    if (openFolder != row.folderName) return null
                    openFolder = null
                }
                is ScenarioListItem.EventItem -> if (!append(row.item, openFolder)) return null
            }
        }
        if (openFolder != null || events.size != currentEvents.size) return null
        return ReorderedScenarioLayout(events, folders)
    }

    /**
     * Computes the effective folder context at [targetIndex] in the list.
     * Returns null if [targetIndex] is outside any folder or after a folder boundary.
     */
    fun getEffectiveFolderAt(items: List<ScenarioListItem>, targetIndex: Int): String? {
        var activeFolder: String? = null
        for (i in 0 until targetIndex.coerceAtMost(items.size)) {
            when (val item = items[i]) {
                is ScenarioListItem.FolderHeader -> {
                    activeFolder = if (item.isExpanded) item.name else null
                }
                is ScenarioListItem.FolderEndBoundary -> {
                    activeFolder = null
                }
                is ScenarioListItem.EventItem -> { /* preserves current activeFolder */ }
            }
        }
        return activeFolder
    }

    /**
     * Moves an item from [fromIndex] to [toIndex] respecting folder boundaries and
     * collapsed folder integrity.
     */
    fun moveItem(
        items: List<ScenarioListItem>,
        fromIndex: Int,
        toIndex: Int,
    ): List<ScenarioListItem> {
        if (fromIndex !in items.indices || toIndex !in items.indices || fromIndex == toIndex) {
            return items
        }

        val list = items.toMutableList()
        val draggedItem = list[fromIndex]

        // End markers cannot be dragged. Headers can only be moved when all folders are collapsed.
        if (draggedItem is ScenarioListItem.FolderEndBoundary ||
            (draggedItem is ScenarioListItem.FolderHeader && items.any { it is ScenarioListItem.FolderHeader && it.isExpanded })) {
            return items
        }

        val item = list.removeAt(fromIndex)
        list.add(toIndex, item)
        return list
    }
}

internal data class ReorderedScenarioLayout(val events: List<ScreenEvent>, val folders: List<ScenarioFolder>)
