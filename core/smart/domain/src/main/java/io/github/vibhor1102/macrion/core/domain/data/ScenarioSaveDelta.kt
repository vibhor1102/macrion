package io.github.vibhor1102.macrion.core.domain.data

import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.intent.IntentExtra
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.EventToggle
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario

/** Outcome of saving an incremental editor draft against Room's `graph_revision` fence. */
sealed interface ScenarioSaveResult {
    data object Saved : ScenarioSaveResult
    data object Conflict : ScenarioSaveResult
    data object Deleted : ScenarioSaveResult
    data object Error : ScenarioSaveResult
}

/** Minimal write-set computed by diffing an edited draft against its loaded Room baseline snapshot. */
data class ScenarioSaveDelta(
    val scenarioId: Long,
    val expectedGraphRevision: Long,
    val scenario: Scenario,
    val scenarioChanged: Boolean,
    val addedEvents: List<Event> = emptyList(),
    val updatedEventHeaders: List<Event> = emptyList(),
    val removedEventIds: List<Long> = emptyList(),
    val eventChildDeltas: List<EventChildDelta> = emptyList(),
    val addedCounters: List<Counter> = emptyList(),
    val updatedCounters: List<Counter> = emptyList(),
    val removedCounterNames: List<String> = emptyList(),
) {
    val isNoOp: Boolean
        get() = !scenarioChanged &&
            addedEvents.isEmpty() &&
            updatedEventHeaders.isEmpty() &&
            removedEventIds.isEmpty() &&
            eventChildDeltas.isEmpty() &&
            addedCounters.isEmpty() &&
            updatedCounters.isEmpty() &&
            removedCounterNames.isEmpty()
}

data class EventChildDelta(
    val eventDbId: Long,
    val addedConditions: List<Condition> = emptyList(),
    val updatedConditions: List<UpdatedConditionDelta> = emptyList(),
    val removedConditions: List<RemovedConditionRef> = emptyList(),
    val addedActions: List<Action> = emptyList(),
    val updatedActions: List<Action> = emptyList(),
    val removedActionIds: List<Long> = emptyList(),
    val actionChildDeltas: List<ActionChildDelta> = emptyList(),
) {
    val isEmpty: Boolean
        get() = addedConditions.isEmpty() &&
            updatedConditions.isEmpty() &&
            removedConditions.isEmpty() &&
            addedActions.isEmpty() &&
            updatedActions.isEmpty() &&
            removedActionIds.isEmpty() &&
            actionChildDeltas.isEmpty()
}

data class UpdatedConditionDelta(
    val condition: Condition,
    /** Set when an existing image condition was replaced or changed path/type so the old file can be cleaned up. */
    val previousImagePath: String? = null,
)

data class RemovedConditionRef(
    val id: Long,
    val imagePath: String?,
)

data class IndexedSplitItem(
    val action: Action,
    val priority: Int,
)

data class ActionChildDelta(
    val actionDbId: Long,
    val addedExtras: List<IntentExtra<out Any>> = emptyList(),
    val updatedExtras: List<IntentExtra<out Any>> = emptyList(),
    val removedExtraIds: List<Long> = emptyList(),
    val addedToggles: List<EventToggle> = emptyList(),
    val updatedToggles: List<EventToggle> = emptyList(),
    val removedToggleIds: List<Long> = emptyList(),
    val addedSplitItems: List<IndexedSplitItem> = emptyList(),
    val updatedSplitItems: List<IndexedSplitItem> = emptyList(),
    val removedSplitItemIds: List<Long> = emptyList(),
) {
    val isEmpty: Boolean
        get() = addedExtras.isEmpty() &&
            updatedExtras.isEmpty() &&
            removedExtraIds.isEmpty() &&
            addedToggles.isEmpty() &&
            updatedToggles.isEmpty() &&
            removedToggleIds.isEmpty() &&
            addedSplitItems.isEmpty() &&
            updatedSplitItems.isEmpty() &&
            removedSplitItemIds.isEmpty()
}
