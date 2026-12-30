package io.github.vibhor1102.macrion.core.domain.data

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.intent.IntentExtra
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.EventToggle
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioContent

/**
 * Computes a minimal [ScenarioSaveDelta] between a loaded Room [ScenarioContent] baseline and the
 * current editor draft. Uses reference-identity (`===`) fast paths so untouched events, conditions,
 * actions, and counters are skipped in O(1) without allocating intermediate collections.
 */
object ScenarioDeltaBuilder {

    fun build(
        baseline: ScenarioContent,
        editedScenario: Scenario,
        editedEvents: List<Event>,
        editedCounters: List<Counter>,
    ): ScenarioSaveDelta {
        val scenarioDbId = baseline.scenario.id.databaseId
        check(editedScenario.id.databaseId == scenarioDbId) {
            "Edited scenario ID ${editedScenario.id.databaseId} does not match baseline $scenarioDbId"
        }

        val scenarioChanged = hasScenarioChanged(baseline.scenario, editedScenario)

        val baseEventsById = HashMap<Long, Event>(baseline.screenEvents.size + baseline.triggerEvents.size)
        for (event in baseline.screenEvents) baseEventsById[event.id.databaseId] = event
        for (event in baseline.triggerEvents) baseEventsById[event.id.databaseId] = event

        val addedEvents = mutableListOf<Event>()
        val updatedEventHeaders = mutableListOf<Event>()
        val eventChildDeltas = mutableListOf<EventChildDelta>()
        val seenEventIds = HashSet<Identifier>(editedEvents.size)

        for (event in editedEvents) {
            val id = event.id
            check(seenEventIds.add(id)) { "A draft event appears more than once: $id" }
            if (!id.isInDatabase()) {
                addedEvents.add(event)
                continue
            }

            val baseEvent = checkNotNull(baseEventsById.remove(id.databaseId)) {
                "Saved event ${id.databaseId} no longer belongs to scenario $scenarioDbId"
            }

            // Fast path: untouched data class instance.
            if (baseEvent === event) continue

            if (hasEventHeaderChanged(baseEvent, event)) {
                updatedEventHeaders.add(event)
            }

            val childDelta = diffEventChildren(baseEvent, event)
            if (!childDelta.isEmpty) {
                eventChildDeltas.add(childDelta)
            }
        }

        val removedEventIds = baseEventsById.keys.toList()

        // Counters diff keyed by counterName.
        val baseCountersByName = HashMap<String, Counter>(baseline.counters.size)
        for (counter in baseline.counters) baseCountersByName[counter.counterName] = counter

        val addedCounters = mutableListOf<Counter>()
        val updatedCounters = mutableListOf<Counter>()
        val seenCounterNames = HashSet<String>(editedCounters.size)

        for (counter in editedCounters) {
            check(seenCounterNames.add(counter.counterName)) {
                "Duplicate counter name in draft: ${counter.counterName}"
            }
            val baseCounter = baseCountersByName.remove(counter.counterName)
            when {
                baseCounter == null -> addedCounters.add(counter)
                baseCounter === counter -> Unit
                baseCounter != counter -> updatedCounters.add(counter)
            }
        }

        val removedCounterNames = baseCountersByName.keys.toList()

        return ScenarioSaveDelta(
            scenarioId = scenarioDbId,
            expectedGraphRevision = baseline.graphRevision,
            scenario = editedScenario,
            scenarioChanged = scenarioChanged,
            addedEvents = addedEvents,
            updatedEventHeaders = updatedEventHeaders,
            removedEventIds = removedEventIds,
            eventChildDeltas = eventChildDeltas,
            addedCounters = addedCounters,
            updatedCounters = updatedCounters,
            removedCounterNames = removedCounterNames,
        )
    }

    private fun hasScenarioChanged(base: Scenario, edited: Scenario): Boolean {
        if (base === edited) return false
        return base.name.trim() != edited.name.trim() ||
            base.detectionQuality != edited.detectionQuality ||
            base.computeRate != edited.computeRate ||
            base.randomize != edited.randomize ||
            base.keepScreenOn != edited.keepScreenOn ||
            base.folders != edited.folders
    }

    private fun hasEventHeaderChanged(base: Event, edited: Event): Boolean {
        if (base::class != edited::class) return true
        return when {
            base is ScreenEvent && edited is ScreenEvent ->
                base.id != edited.id ||
                    base.scenarioId != edited.scenarioId ||
                    base.name != edited.name ||
                    base.conditionOperator != edited.conditionOperator ||
                    base.enabledOnStart != edited.enabledOnStart ||
                    base.priority != edited.priority ||
                    base.keepDetecting != edited.keepDetecting ||
                    base.cooldownMs != edited.cooldownMs ||
                    base.folder != edited.folder
            base is TriggerEvent && edited is TriggerEvent ->
                base.id != edited.id ||
                    base.scenarioId != edited.scenarioId ||
                    base.name != edited.name ||
                    base.conditionOperator != edited.conditionOperator ||
                    base.enabledOnStart != edited.enabledOnStart
            else -> true
        }
    }

    private fun diffEventChildren(baseEvent: Event, editedEvent: Event): EventChildDelta {
        val eventDbId = baseEvent.id.databaseId

        // Conditions
        val addedConditions = mutableListOf<Condition>()
        val updatedConditions = mutableListOf<UpdatedConditionDelta>()
        val removedConditions = mutableListOf<RemovedConditionRef>()
        if (baseEvent.conditions !== editedEvent.conditions) {
            val baseCondById = HashMap<Long, Condition>(baseEvent.conditions.size)
            for (c in baseEvent.conditions) baseCondById[c.id.databaseId] = c
            val seenCondIds = HashSet<Identifier>(editedEvent.conditions.size)

            for (cond in editedEvent.conditions) {
                val id = cond.id
                check(seenCondIds.add(id)) { "A draft condition appears more than once: $id" }
                if (!id.isInDatabase()) {
                    addedConditions.add(cond)
                    continue
                }
                val baseCond = checkNotNull(baseCondById.remove(id.databaseId)) {
                    "Saved condition ${id.databaseId} no longer belongs to event $eventDbId"
                }
                if (baseCond === cond || baseCond == cond) continue
                val oldPath = (baseCond as? ScreenCondition.Image)?.path
                val newPath = (cond as? ScreenCondition.Image)?.path
                val previousImagePath = if (oldPath != null && oldPath != newPath) oldPath else null
                updatedConditions.add(UpdatedConditionDelta(cond, previousImagePath))
            }
            for (removed in baseCondById.values) {
                removedConditions.add(
                    RemovedConditionRef(
                        id = removed.id.databaseId,
                        imagePath = (removed as? ScreenCondition.Image)?.path,
                    ),
                )
            }
        }

        // Actions + action children
        val addedActions = mutableListOf<Action>()
        val updatedActions = mutableListOf<Action>()
        val removedActionIds = mutableListOf<Long>()
        val actionChildDeltas = mutableListOf<ActionChildDelta>()
        if (baseEvent.actions !== editedEvent.actions) {
            val baseActById = HashMap<Long, Action>(baseEvent.actions.size)
            for (a in baseEvent.actions) baseActById[a.id.databaseId] = a
            val seenActIds = HashSet<Identifier>(editedEvent.actions.size)

            for (action in editedEvent.actions) {
                val id = action.id
                check(seenActIds.add(id)) { "A draft action appears more than once: $id" }
                if (!id.isInDatabase()) {
                    addedActions.add(action)
                    continue
                }
                val baseAction = checkNotNull(baseActById.remove(id.databaseId)) {
                    "Saved action ${id.databaseId} no longer belongs to event $eventDbId"
                }
                if (baseAction === action) continue

                if (hasActionHeaderChanged(baseAction, action)) {
                    updatedActions.add(action)
                }

                val actionChildDelta = diffActionChildren(baseAction, action)
                if (!actionChildDelta.isEmpty) {
                    actionChildDeltas.add(actionChildDelta)
                }
            }
            removedActionIds.addAll(baseActById.keys)
        }

        return EventChildDelta(
            eventDbId = eventDbId,
            addedConditions = addedConditions,
            updatedConditions = updatedConditions,
            removedConditions = removedConditions,
            addedActions = addedActions,
            updatedActions = updatedActions,
            removedActionIds = removedActionIds,
            actionChildDeltas = actionChildDeltas,
        )
    }

    private fun hasActionHeaderChanged(base: Action, edited: Action): Boolean {
        if (base::class != edited::class) return true
        return when {
            base is Intent && edited is Intent ->
                base.id != edited.id ||
                    base.eventId != edited.eventId ||
                    base.name != edited.name ||
                    base.priority != edited.priority ||
                    base.isAdvanced != edited.isAdvanced ||
                    base.isBroadcast != edited.isBroadcast ||
                    base.intentAction != edited.intentAction ||
                    base.componentName != edited.componentName ||
                    base.flags != edited.flags
            base is ToggleEvent && edited is ToggleEvent ->
                base.id != edited.id ||
                    base.eventId != edited.eventId ||
                    base.name != edited.name ||
                    base.priority != edited.priority ||
                    base.toggleAll != edited.toggleAll ||
                    base.toggleAllType != edited.toggleAllType
            base is SplitAction && edited is SplitAction ->
                base.id != edited.id ||
                    base.eventId != edited.eventId ||
                    base.name != edited.name ||
                    base.priority != edited.priority
            else -> base != edited
        }
    }

    private fun diffActionChildren(base: Action, edited: Action): ActionChildDelta {
        val actionDbId = base.id.databaseId

        // Intent extras
        val baseExtras = (base as? Intent)?.extras.orEmpty()
        val newExtras = (edited as? Intent)?.extras.orEmpty()
        val addedExtras = mutableListOf<IntentExtra<out Any>>()
        val updatedExtras = mutableListOf<IntentExtra<out Any>>()
        val removedExtraIds = mutableListOf<Long>()
        if (baseExtras !== newExtras && (baseExtras.isNotEmpty() || newExtras.isNotEmpty())) {
            val baseById = HashMap<Long, IntentExtra<out Any>>(baseExtras.size)
            for (e in baseExtras) baseById[e.id.databaseId] = e
            val seen = HashSet<Identifier>(newExtras.size)
            for (extra in newExtras) {
                val id = extra.id
                check(seen.add(id)) { "A draft intent extra appears more than once: $id" }
                if (!id.isInDatabase()) {
                    addedExtras.add(extra)
                    continue
                }
                val old = checkNotNull(baseById.remove(id.databaseId)) {
                    "Saved intent extra ${id.databaseId} no longer belongs to action $actionDbId"
                }
                if (old !== extra && old != extra) updatedExtras.add(extra)
            }
            removedExtraIds.addAll(baseById.keys)
        }

        // Event toggles (retain all baseline toggles so legacy hidden rows are deleted when toggleAll is enabled)
        val baseToggles = (base as? ToggleEvent)?.eventToggles.orEmpty()
        val newToggles = (edited as? ToggleEvent)?.takeIf { !it.toggleAll }?.eventToggles.orEmpty()
        val addedToggles = mutableListOf<EventToggle>()
        val updatedToggles = mutableListOf<EventToggle>()
        val removedToggleIds = mutableListOf<Long>()
        if (baseToggles !== newToggles && (baseToggles.isNotEmpty() || newToggles.isNotEmpty())) {
            val baseById = HashMap<Long, EventToggle>(baseToggles.size)
            for (t in baseToggles) baseById[t.id.databaseId] = t
            val seen = HashSet<Identifier>(newToggles.size)
            for (toggle in newToggles) {
                val id = toggle.id
                check(seen.add(id)) { "A draft event toggle appears more than once: $id" }
                if (!id.isInDatabase()) {
                    addedToggles.add(toggle)
                    continue
                }
                val old = checkNotNull(baseById.remove(id.databaseId)) {
                    "Saved event toggle ${id.databaseId} no longer belongs to action $actionDbId"
                }
                if (old !== toggle && old != toggle) updatedToggles.add(toggle)
            }
            removedToggleIds.addAll(baseById.keys)
        }

        // Split action sub-items (priority is exact list index)
        val baseSplits = (base as? SplitAction)?.subActions.orEmpty()
        val newSplits = (edited as? SplitAction)?.subActions.orEmpty()
        val addedSplits = mutableListOf<IndexedSplitItem>()
        val updatedSplits = mutableListOf<IndexedSplitItem>()
        val removedSplitIds = mutableListOf<Long>()
        if (baseSplits !== newSplits && (baseSplits.isNotEmpty() || newSplits.isNotEmpty())) {
            val baseById = HashMap<Long, Pair<Action, Int>>(baseSplits.size)
            baseSplits.forEachIndexed { idx, item -> baseById[item.id.databaseId] = item to idx }
            val seen = HashSet<Identifier>(newSplits.size)
            newSplits.forEachIndexed { idx, item ->
                val id = item.id
                check(seen.add(id)) { "A draft split sub-action appears more than once: $id" }
                if (!id.isInDatabase()) {
                    addedSplits.add(IndexedSplitItem(item, idx))
                    return@forEachIndexed
                }
                val (oldItem, oldIdx) = checkNotNull(baseById.remove(id.databaseId)) {
                    "Saved split sub-action ${id.databaseId} no longer belongs to action $actionDbId"
                }
                if (oldIdx != idx || (oldItem !== item && oldItem != item)) {
                    updatedSplits.add(IndexedSplitItem(item, idx))
                }
            }
            removedSplitIds.addAll(baseById.keys)
        }

        return ActionChildDelta(
            actionDbId = actionDbId,
            addedExtras = addedExtras,
            updatedExtras = updatedExtras,
            removedExtraIds = removedExtraIds,
            addedToggles = addedToggles,
            updatedToggles = updatedToggles,
            removedToggleIds = removedToggleIds,
            addedSplitItems = addedSplits,
            updatedSplitItems = updatedSplits,
            removedSplitItemIds = removedSplitIds,
        )
    }
}
