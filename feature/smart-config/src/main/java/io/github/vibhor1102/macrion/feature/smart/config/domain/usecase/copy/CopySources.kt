/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy

import android.util.Log
import io.github.vibhor1102.macrion.core.base.extensions.retryFailedRead
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.base.interfaces.Completable
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.copy.model.EventChildrenForCopy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

internal fun <T> Flow<List<T>>.observeSavedCopySources(
    dispatcher: CoroutineDispatcher,
    category: String,
): Flow<List<T>> = observeSavedCopyData(dispatcher, category).map { it.orEmpty() }

@OptIn(ExperimentalCoroutinesApi::class)
internal fun Flow<Boolean>.withSavedCopyAvailability(
    savedAvailability: Flow<Boolean>,
    dispatcher: CoroutineDispatcher,
): Flow<Boolean> = distinctUntilChanged()
    .flatMapLatest { hasDraftItems ->
        if (hasDraftItems) flowOf(true)
        else savedAvailability.observeSavedCopyData(dispatcher, "item availability").map { it == true }
    }
    .distinctUntilChanged()

private fun <T : Any> Flow<T>.observeSavedCopyData(
    dispatcher: CoroutineDispatcher,
    category: String,
): Flow<T?> = retryFailedRead { error ->
    Log.w("SmartCopy", "Could not read saved $category for copying", error)
}.flowOn(dispatcher)

internal fun <T : Completable> groupCopyableEventChildren(
    currentEventId: Identifier?,
    currentEventChildren: List<T>,
    scenarioEvents: List<Event>,
    scenarioChildren: List<T>,
    savedChildren: List<T>,
    parentId: (T) -> Identifier,
): EventChildrenForCopy<T> {
    val scenarioEventIds = scenarioEvents.mapTo(mutableSetOf(), Event::id)
    return EventChildrenForCopy(
        thisEvent = currentEventChildren.filter { it.isComplete() },
        thisScenario = scenarioChildren.filter { parentId(it) != currentEventId && it.isComplete() },
        otherScenario = savedChildren.filter { parentId(it) !in scenarioEventIds && it.isComplete() },
    )
}
