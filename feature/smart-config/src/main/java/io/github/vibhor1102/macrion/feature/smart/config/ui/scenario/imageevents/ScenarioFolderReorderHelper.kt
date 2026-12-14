/*
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.imageevents

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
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

    /** Rows record their preview membership, so feedback does not scan the list for every row. */
    fun getEffectiveFolderAt(items: List<ScenarioListItem>, targetIndex: Int): String? =
        when (val previous = items.getOrNull(targetIndex - 1)) {
            is ScenarioListItem.FolderHeader -> previous.name.takeIf { previous.isExpanded }
            is ScenarioListItem.EventItem -> previous.folderName
            else -> null
        }

    internal fun folderEnd(items: List<ScenarioListItem>, index: Int): Int {
        val header = items[index] as ScenarioListItem.FolderHeader
        if (!header.isExpanded) return index
        return (index + 1..items.lastIndex).first { items[it] is ScenarioListItem.FolderEndBoundary }
    }

    /** A folder and its members move as a single unit, including for menu actions. */
    private fun blockAt(items: List<ScenarioListItem>, index: Int): IntRange {
        val start = when (val row = items[index]) {
            is ScenarioListItem.FolderHeader -> index
            is ScenarioListItem.FolderEndBoundary -> indexOfHeader(items, row.folderName)
            is ScenarioListItem.EventItem -> row.folderName?.let { indexOfHeader(items, it) } ?: return index..index
        }
        return start..folderEnd(items, start)
    }

    private fun indexOfHeader(items: List<ScenarioListItem>, name: String) =
        items.indexOfFirst { it is ScenarioListItem.FolderHeader && it.name == name }

    fun moveItem(
        items: List<ScenarioListItem>,
        fromIndex: Int,
        toIndex: Int,
    ): List<ScenarioListItem> {
        if (fromIndex !in items.indices || toIndex !in items.indices || fromIndex == toIndex) return items
        return when (val row = items[fromIndex]) {
            is ScenarioListItem.FolderEndBoundary -> items
            is ScenarioListItem.EventItem -> items.toMutableList().apply {
                removeAt(fromIndex)
                add(toIndex, row.copy(folderName = getEffectiveFolderAt(this, toIndex)))
            }
            is ScenarioListItem.FolderHeader -> {
                val source = blockAt(items, fromIndex)
                if (toIndex in source) return items
                val target = blockAt(items, toIndex)
                val block = items.slice(source)
                items.toMutableList().apply {
                    subList(source.first, source.last + 1).clear()
                    addAll(if (fromIndex < toIndex) target.last + 1 - block.size else target.first, block)
                }
            }
        }
    }

    /** Use an expanded projection for direct moves, leaving the saved expansion preferences alone. */
    internal fun moveToFolder(
        events: List<UiImageEvent>,
        folders: List<ScenarioFolder>,
        eventId: Identifier,
        destination: String?,
    ): ReorderedScenarioLayout? {
        val rows = buildVisibleItems(events, folders, emptySet())
        val from = rows.indexOfFirst { it is ScenarioListItem.EventItem && it.item.event.id == eventId }
        val event = rows.getOrNull(from) as? ScenarioListItem.EventItem ?: return null
        if (event.folderName == destination) return null

        // Append inside the destination, or just after the source folder when ungrouping.
        val end = rows.indexOfFirst {
            it is ScenarioListItem.FolderEndBoundary && it.folderName == (destination ?: event.folderName)
        }
        if (end < 0) return null
        val to = if (destination != null && from < end) end - 1 else end
        return applyLayout(rows, moveItem(rows, from, to), events, folders, emptySet())
    }
}

internal data class ReorderedScenarioLayout(val events: List<ScreenEvent>, val folders: List<ScenarioFolder>)
