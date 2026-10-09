/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.core.settings.domain.model

/** The values used by the scenario lists to apply the shared sort preference. */
data class ScenarioSortItem(
    val id: Long?,
    val name: String,
    val lastStartTimestamp: Long,
    val startCount: Long,
    val uuid: String? = null,
) {
    /** Advanced macros keep their native UUID instead of receiving a synthetic database id. */
    constructor(
        uuid: String,
        name: String,
        lastStartTimestamp: Long,
        startCount: Long,
    ) : this(null, name, lastStartTimestamp, startCount, uuid)

    init {
        require((id == null) != (uuid == null)) { "A sort item must have one native identity" }
    }
}

/**
 * Sorts any scenario-list representation using the same rules as the home screen.
 *
 * Ties are resolved by case-insensitive name and then native identity so that a list does not
 * jump around when two scenarios have the same primary sort value. Database ids retain their
 * numeric order; Advanced UUIDs use lexical order. Numeric identities precede UUIDs on a tie.
 */
fun <T> Iterable<T>.sortedByScenarioSortSettings(
    settings: ScenarioSortSettings,
    item: (T) -> ScenarioSortItem,
): List<T> = sortedWith { left, right ->
    val leftItem = item(left)
    val rightItem = item(right)

    val primaryComparison = when (settings.type) {
        ScenarioSortType.NAME -> compareValues(leftItem.name, rightItem.name)
        ScenarioSortType.RECENT -> compareValues(leftItem.lastStartTimestamp, rightItem.lastStartTimestamp)
        ScenarioSortType.MOST_USED -> compareValues(leftItem.startCount, rightItem.startCount)
    }

    val orderedPrimaryComparison = when (settings.type) {
        ScenarioSortType.NAME -> if (settings.inverted) -primaryComparison else primaryComparison
        ScenarioSortType.RECENT,
        ScenarioSortType.MOST_USED,
        -> if (settings.inverted) primaryComparison else -primaryComparison
    }

    orderedPrimaryComparison
        .takeIf { it != 0 }
        ?: compareValues(leftItem.name.lowercase(), rightItem.name.lowercase())
            .takeIf { it != 0 }
        ?: compareNativeIdentities(leftItem, rightItem)
}

private fun compareNativeIdentities(left: ScenarioSortItem, right: ScenarioSortItem): Int = when {
    left.id != null && right.id != null -> left.id.compareTo(right.id)
    left.uuid != null && right.uuid != null -> left.uuid.compareTo(right.uuid)
    left.id != null -> -1
    else -> 1
}
