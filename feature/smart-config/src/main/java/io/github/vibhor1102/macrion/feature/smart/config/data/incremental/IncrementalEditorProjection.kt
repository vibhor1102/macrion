package io.github.vibhor1102.macrion.feature.smart.config.data.incremental

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioFolder

/**
 * Lightweight lazy preview handle exposed by the editor projection.
 *
 * Holds zero `Bitmap` allocations so browsing or editing a 250–500 event scenario never
 * triggers eager full-resolution decodes. UI layers resolve thumbnails on demand via
 * the content-addressed `PackedThumbnailAtlas`.
 */
data class ConditionPreviewRef(
    val conditionId: Identifier,
    val assetKey: String?,
    val fullWidth: Int,
    val fullHeight: Int,
    val rotationDeg: Int,
    val isImage: Boolean,
)

/**
 * Immutable, structurally shared projection node for a single [Event].
 *
 * Keyed by [Identifier] (preserving temp IDs for unsaved events so they never collapse onto `0L`).
 * Untouched nodes retain the exact same object identity across edits so Compose lists,
 * validity checks, and diff engines skip them in O(1).
 */
data class EventProjectionNode(
    val eventId: Identifier,
    val isScreenEvent: Boolean,
    val priority: Int,
    val event: Event,
    val isValid: Boolean,
    val isDirty: Boolean,
    val outgoingToggleTargets: Set<Identifier>,
    val previewRefs: List<ConditionPreviewRef>,
    val revision: Long,
)

/** Minimal delta describing what changed between two [EditorProjectionSnapshot] versions. */
data class EditorGraphDelta(
    val fromVersion: Long,
    val toVersion: Long,
    val addedEventIds: Set<Identifier>,
    val removedEventIds: Set<Identifier>,
    val updatedEventIds: Set<Identifier>,
    val orderChanged: Boolean,
    val recomputedNodes: Int,
    val reusedNodes: Int,
)

/**
 * Immutable versioned snapshot of an open scenario editor session.
 *
 * Every aggregate flag (`hasChanged`, `canSave`) and reference query (`isEventReferenced`)
 * runs in **O(1)** instead of scanning/sorting the entire event graph on every edit.
 * Full [scenario] state (including [folders]) is tracked so layout updates never drift.
 */
class EditorProjectionSnapshot internal constructor(
    val version: Long,
    val scenario: Scenario,
    val scenarioValid: Boolean,
    val scenarioDirty: Boolean,
    val structureDirty: Boolean,
    val screenEventOrder: List<Identifier>,
    val triggerEventOrder: List<Identifier>,
    val eventsById: Map<Identifier, EventProjectionNode>,
    val referencedByEventId: Map<Identifier, Set<Identifier>>,
    val dirtyEventCount: Int,
    val invalidEventCount: Int,
    val lastDelta: EditorGraphDelta?,
) {
    val scenarioId: Identifier get() = scenario.id
    val scenarioName: String get() = scenario.name
    val folders: List<ScenarioFolder> get() = scenario.folders

    /** O(1) save eligibility check (replaces full O(N) `itemCanBeSaved` scan). */
    val canSave: Boolean
        get() = scenarioValid &&
            invalidEventCount == 0 &&
            (screenEventOrder.isNotEmpty() || triggerEventOrder.isNotEmpty())

    /** O(1) dirty check (replaces full O(N) deep `ref != edit` structural equality scan). */
    val hasChanged: Boolean
        get() = scenarioDirty || dirtyEventCount > 0 || structureDirty

    /** O(1) lookup answering whether any other event toggles [eventId]. */
    fun isEventReferenced(eventId: Identifier): Boolean {
        val referrers = referencedByEventId[eventId] ?: return false
        return referrers.any { it != eventId }
    }

    /** Returns the events that directly toggle [eventId] via [ToggleEvent]. */
    fun getReferrers(eventId: Identifier): Set<Identifier> =
        referencedByEventId[eventId].orEmpty()

    /** Returns all unique non-null condition asset keys referenced in the scenario. */
    fun collectAssetKeys(): Set<String> = buildSet {
        for (node in eventsById.values) {
            for (ref in node.previewRefs) {
                ref.assetKey?.let(::add)
            }
        }
    }
}

/**
 * Lightweight immutable overlay map for O(1) persistent edits on large event graphs.
 *
 * Avoids copying the entire N-entry `HashMap` on every single-event edit. Automatically
 * compacts back into a flat `HashMap` once [overlayDepth] reaches [MAX_OVERLAY_DEPTH],
 * keeping lookups O(1) with bounded chain depth.
 */
private class PersistentOverlayMap<K, V> private constructor(
    private val base: Map<K, V>,
    private val patch: Map<K, V>,
    private val removed: Set<K>,
    private val overlayDepth: Int,
) : AbstractMap<K, V>() {

    val depth: Int get() = overlayDepth

    override val size: Int = run {
        var count = base.size - removed.size
        for (k in patch.keys) {
            if (!base.containsKey(k)) count++
        }
        count
    }

    override fun containsKey(key: K): Boolean =
        when {
            removed.contains(key) -> false
            patch.containsKey(key) -> true
            else -> base.containsKey(key)
        }

    override fun get(key: K): V? =
        when {
            removed.contains(key) -> null
            patch.containsKey(key) -> patch[key]
            else -> base[key]
        }

    override val entries: Set<Map.Entry<K, V>>
        get() = flattenToHashMap().entries

    fun withPut(key: K, value: V): Map<K, V> {
        if (overlayDepth >= MAX_OVERLAY_DEPTH) {
            val flat = flattenToHashMap()
            flat[key] = value
            return flat
        }
        val nextPatch = HashMap<K, V>(patch.size + 1).apply {
            putAll(patch)
            put(key, value)
        }
        val nextRemoved = if (removed.contains(key)) removed - key else removed
        return PersistentOverlayMap(base, nextPatch, nextRemoved, overlayDepth + 1)
    }

    fun withRemove(key: K): Map<K, V> {
        if (!containsKey(key)) return this
        if (overlayDepth >= MAX_OVERLAY_DEPTH) {
            val flat = flattenToHashMap()
            flat.remove(key)
            return flat
        }
        val nextPatch = if (patch.containsKey(key)) patch - key else patch
        val nextRemoved = if (base.containsKey(key)) removed + key else removed
        return PersistentOverlayMap(base, nextPatch, nextRemoved, overlayDepth + 1)
    }

    fun flattenToHashMap(): HashMap<K, V> = HashMap<K, V>(size + 4).apply {
        putAll(base)
        for (k in removed) remove(k)
        putAll(patch)
    }

    companion object {
        const val MAX_OVERLAY_DEPTH = 32

        fun <K, V> put(map: Map<K, V>, key: K, value: V): Map<K, V> =
            if (map is PersistentOverlayMap<K, V>) map.withPut(key, value)
            else PersistentOverlayMap(map, mapOf(key to value), emptySet(), 1)

        fun <K, V> remove(map: Map<K, V>, key: K): Map<K, V> =
            if (map is PersistentOverlayMap<K, V>) map.withRemove(key)
            else PersistentOverlayMap(map, emptyMap(), if (map.containsKey(key)) setOf(key) else emptySet(), 1)
    }
}

/**
 * Incremental, immutable editor view projection controller.
 *
 * Designed as an opt-in replacement for the O(N) full-list `combine` / `ref != edit` /
 * `mapIndexed(withPriority)` / `sortedByPriority()` recomputation pattern in
 * `ListEditor`, `EventsEditor`, `ScenarioEditor`, and `EditionState`.
 *
 * All identities use full [Identifier] values (never raw `databaseId`), so unsaved temp-ID
 * events coexist cleanly alongside persisted events.
 */
class IncrementalEditorSession {

    private var referenceScenario: Scenario? = null
    private var referenceEventsById: Map<Identifier, Event> = emptyMap()
    private var referenceScreenOrder: List<Identifier> = emptyList()
    private var referenceTriggerOrder: List<Identifier> = emptyList()

    private var _snapshot: EditorProjectionSnapshot? = null
    val snapshot: EditorProjectionSnapshot
        get() = checkNotNull(_snapshot) { "IncrementalEditorSession has not been loaded" }

    fun isLoaded(): Boolean = _snapshot != null

    /** Clears all retained snapshot and reference state on editor close to avoid leaks. */
    fun clear() {
        referenceScenario = null
        referenceEventsById = emptyMap()
        referenceScreenOrder = emptyList()
        referenceTriggerOrder = emptyList()
        _snapshot = null
    }

    /** Current `PersistentOverlayMap` depth for verification that long sessions stay bounded. */
    fun currentOverlayDepth(): Int {
        val map = _snapshot?.eventsById ?: return 0
        return if (map is PersistentOverlayMap<*, *>) map.depth else 0
    }

    /** Initializes the immutable snapshot and inverted `ToggleEvent` adjacency index. */
    fun load(
        scenario: Scenario,
        screenEvents: List<ScreenEvent>,
        triggerEvents: List<TriggerEvent>,
    ): EditorProjectionSnapshot {
        val sortedScreen = screenEvents.sortedBy { it.priority }
        val allRefEvents = HashMap<Identifier, Event>(sortedScreen.size + triggerEvents.size)
        val nodes = LinkedHashMap<Identifier, EventProjectionNode>(sortedScreen.size + triggerEvents.size)
        val screenOrder = ArrayList<Identifier>(sortedScreen.size)
        val triggerOrder = ArrayList<Identifier>(triggerEvents.size)
        val reverseIndex = HashMap<Identifier, MutableSet<Identifier>>()
        var invalidCount = 0

        for ((index, event) in sortedScreen.withIndex()) {
            val id = event.id
            val node = buildNode(
                event = event,
                priority = index,
                reference = event,
                revision = 1L,
            )
            allRefEvents[id] = event
            nodes[id] = node
            screenOrder.add(id)
            if (!node.isValid) invalidCount++
            addReverseRefs(reverseIndex, id, node.outgoingToggleTargets)
        }

        for ((index, event) in triggerEvents.withIndex()) {
            val id = event.id
            val node = buildNode(
                event = event,
                priority = index,
                reference = event,
                revision = 1L,
            )
            allRefEvents[id] = event
            nodes[id] = node
            triggerOrder.add(id)
            if (!node.isValid) invalidCount++
            addReverseRefs(reverseIndex, id, node.outgoingToggleTargets)
        }

        referenceScenario = scenario
        referenceEventsById = allRefEvents
        referenceScreenOrder = screenOrder
        referenceTriggerOrder = triggerOrder

        val initial = EditorProjectionSnapshot(
            version = 1L,
            scenario = scenario,
            scenarioValid = scenario.name.isNotBlank(),
            scenarioDirty = false,
            structureDirty = false,
            screenEventOrder = screenOrder,
            triggerEventOrder = triggerOrder,
            eventsById = nodes,
            referencedByEventId = freezeReverseIndex(reverseIndex),
            dirtyEventCount = 0,
            invalidEventCount = invalidCount,
            lastDelta = null,
        )
        _snapshot = initial
        return initial
    }

    /**
     * Updates or inserts a single [Event] in O(1) (plus O(toggle-degree) for inverted edges).
     * Every untouched [EventProjectionNode] keeps its exact object reference.
     */
    fun upsertEvent(event: Event): EditorProjectionSnapshot {
        val current = snapshot
        val eventId = event.id
        val existing = current.eventsById[eventId]
        val reference = referenceEventsById[eventId]

        val isScreen = event is ScreenEvent
        val newScreenOrder: List<Identifier>
        val newTriggerOrder: List<Identifier>
        val orderChanged: Boolean
        val priority: Int

        if (existing != null) {
            newScreenOrder = current.screenEventOrder
            newTriggerOrder = current.triggerEventOrder
            orderChanged = false
            priority = existing.priority
        } else if (isScreen) {
            newScreenOrder = ArrayList<Identifier>(current.screenEventOrder.size + 1).apply {
                addAll(current.screenEventOrder)
                add(eventId)
            }
            newTriggerOrder = current.triggerEventOrder
            orderChanged = true
            priority = newScreenOrder.size - 1
        } else {
            newScreenOrder = current.screenEventOrder
            newTriggerOrder = ArrayList<Identifier>(current.triggerEventOrder.size + 1).apply {
                addAll(current.triggerEventOrder)
                add(eventId)
            }
            orderChanged = true
            priority = newTriggerOrder.size - 1
        }

        val newNode = buildNode(
            event = event,
            priority = priority,
            reference = reference,
            revision = current.version + 1L,
        )

        val newEventsById = PersistentOverlayMap.put(current.eventsById, eventId, newNode)

        val newDirtyCount = current.dirtyEventCount - (if (existing?.isDirty == true) 1 else 0) +
            (if (newNode.isDirty) 1 else 0)
        val newInvalidCount = current.invalidEventCount - (if (existing?.isValid == false) 1 else 0) +
            (if (!newNode.isValid) 1 else 0)

        val newReverse = updateReverseIndex(
            base = current.referencedByEventId,
            sourceEventId = eventId,
            oldTargets = existing?.outgoingToggleTargets.orEmpty(),
            newTargets = newNode.outgoingToggleTargets,
        )

        val structureDirty = newScreenOrder != referenceScreenOrder || newTriggerOrder != referenceTriggerOrder
        val delta = EditorGraphDelta(
            fromVersion = current.version,
            toVersion = current.version + 1L,
            addedEventIds = if (existing == null) setOf(eventId) else emptySet(),
            removedEventIds = emptySet(),
            updatedEventIds = if (existing != null) setOf(eventId) else emptySet(),
            orderChanged = orderChanged,
            recomputedNodes = 1,
            reusedNodes = if (existing != null) current.eventsById.size - 1 else current.eventsById.size,
        )

        val next = EditorProjectionSnapshot(
            version = current.version + 1L,
            scenario = current.scenario,
            scenarioValid = current.scenarioValid,
            scenarioDirty = current.scenarioDirty,
            structureDirty = structureDirty,
            screenEventOrder = newScreenOrder,
            triggerEventOrder = newTriggerOrder,
            eventsById = newEventsById,
            referencedByEventId = newReverse,
            dirtyEventCount = newDirtyCount,
            invalidEventCount = newInvalidCount,
            lastDelta = delta,
        )
        _snapshot = next
        return next
    }

    /**
     * Incrementally synchronizes the screen event list (order, priorities, additions, removals,
     * and edits) while reusing exact object identity for every unchanged [EventProjectionNode].
     */
    fun syncScreenEvents(newEvents: List<ScreenEvent>): EditorProjectionSnapshot {
        val current = snapshot
        val newOrder = newEvents.map { it.id }
        val newIdSet = newOrder.toHashSet()
        val oldIds = current.screenEventOrder

        var eventsById: Map<Identifier, EventProjectionNode> = current.eventsById
        var reverse = current.referencedByEventId
        var dirtyCount = current.dirtyEventCount
        var invalidCount = current.invalidEventCount

        val removedIds = HashSet<Identifier>()
        val addedIds = HashSet<Identifier>()
        val updatedIds = HashSet<Identifier>()
        var reused = current.triggerEventOrder.size

        for (oldId in oldIds) {
            if (oldId !in newIdSet) {
                val removed = eventsById[oldId] ?: continue
                eventsById = PersistentOverlayMap.remove(eventsById, oldId)
                if (removed.isDirty) dirtyCount--
                if (!removed.isValid) invalidCount--
                reverse = updateReverseIndex(reverse, oldId, removed.outgoingToggleTargets, emptySet())
                removedIds.add(oldId)
            }
        }

        for ((index, event) in newEvents.withIndex()) {
            val id = event.id
            val existing = eventsById[id]
            if (existing == null) {
                val node = buildNode(event, index, referenceEventsById[id], current.version + 1L)
                eventsById = PersistentOverlayMap.put(eventsById, id, node)
                if (node.isDirty) dirtyCount++
                if (!node.isValid) invalidCount++
                reverse = updateReverseIndex(reverse, id, emptySet(), node.outgoingToggleTargets)
                addedIds.add(id)
            } else if (existing.priority != index || existing.event != event) {
                val node = buildNode(event, index, referenceEventsById[id], current.version + 1L)
                dirtyCount += (if (node.isDirty) 1 else 0) - (if (existing.isDirty) 1 else 0)
                invalidCount += (if (!node.isValid) 1 else 0) - (if (!existing.isValid) 1 else 0)
                eventsById = PersistentOverlayMap.put(eventsById, id, node)
                reverse = updateReverseIndex(reverse, id, existing.outgoingToggleTargets, node.outgoingToggleTargets)
                updatedIds.add(id)
            } else {
                reused++
            }
        }

        val orderChanged = newOrder != current.screenEventOrder
        if (!orderChanged && addedIds.isEmpty() && removedIds.isEmpty() && updatedIds.isEmpty()) {
            return current
        }

        val structureDirty = newOrder != referenceScreenOrder || current.triggerEventOrder != referenceTriggerOrder
        val next = EditorProjectionSnapshot(
            version = current.version + 1L,
            scenario = current.scenario,
            scenarioValid = current.scenarioValid,
            scenarioDirty = current.scenarioDirty,
            structureDirty = structureDirty,
            screenEventOrder = newOrder,
            triggerEventOrder = current.triggerEventOrder,
            eventsById = eventsById,
            referencedByEventId = reverse,
            dirtyEventCount = dirtyCount,
            invalidEventCount = invalidCount,
            lastDelta = EditorGraphDelta(
                fromVersion = current.version,
                toVersion = current.version + 1L,
                addedEventIds = addedIds,
                removedEventIds = removedIds,
                updatedEventIds = updatedIds,
                orderChanged = orderChanged,
                recomputedNodes = addedIds.size + updatedIds.size,
                reusedNodes = reused,
            ),
        )
        _snapshot = next
        return next
    }

    /**
     * Incrementally synchronizes the trigger event list while reusing exact object identity
     * for every unchanged [EventProjectionNode].
     */
    fun syncTriggerEvents(newEvents: List<TriggerEvent>): EditorProjectionSnapshot {
        val current = snapshot
        val newOrder = newEvents.map { it.id }
        val newIdSet = newOrder.toHashSet()
        val oldIds = current.triggerEventOrder

        var eventsById: Map<Identifier, EventProjectionNode> = current.eventsById
        var reverse = current.referencedByEventId
        var dirtyCount = current.dirtyEventCount
        var invalidCount = current.invalidEventCount

        val removedIds = HashSet<Identifier>()
        val addedIds = HashSet<Identifier>()
        val updatedIds = HashSet<Identifier>()
        var reused = current.screenEventOrder.size

        for (oldId in oldIds) {
            if (oldId !in newIdSet) {
                val removed = eventsById[oldId] ?: continue
                eventsById = PersistentOverlayMap.remove(eventsById, oldId)
                if (removed.isDirty) dirtyCount--
                if (!removed.isValid) invalidCount--
                reverse = updateReverseIndex(reverse, oldId, removed.outgoingToggleTargets, emptySet())
                removedIds.add(oldId)
            }
        }

        for ((index, event) in newEvents.withIndex()) {
            val id = event.id
            val existing = eventsById[id]
            if (existing == null) {
                val node = buildNode(event, index, referenceEventsById[id], current.version + 1L)
                eventsById = PersistentOverlayMap.put(eventsById, id, node)
                if (node.isDirty) dirtyCount++
                if (!node.isValid) invalidCount++
                reverse = updateReverseIndex(reverse, id, emptySet(), node.outgoingToggleTargets)
                addedIds.add(id)
            } else if (existing.priority != index || existing.event != event) {
                val node = buildNode(event, index, referenceEventsById[id], current.version + 1L)
                dirtyCount += (if (node.isDirty) 1 else 0) - (if (existing.isDirty) 1 else 0)
                invalidCount += (if (!node.isValid) 1 else 0) - (if (!existing.isValid) 1 else 0)
                eventsById = PersistentOverlayMap.put(eventsById, id, node)
                reverse = updateReverseIndex(reverse, id, existing.outgoingToggleTargets, node.outgoingToggleTargets)
                updatedIds.add(id)
            } else {
                reused++
            }
        }

        val orderChanged = newOrder != current.triggerEventOrder
        if (!orderChanged && addedIds.isEmpty() && removedIds.isEmpty() && updatedIds.isEmpty()) {
            return current
        }

        val structureDirty = current.screenEventOrder != referenceScreenOrder || newOrder != referenceTriggerOrder
        val next = EditorProjectionSnapshot(
            version = current.version + 1L,
            scenario = current.scenario,
            scenarioValid = current.scenarioValid,
            scenarioDirty = current.scenarioDirty,
            structureDirty = structureDirty,
            screenEventOrder = current.screenEventOrder,
            triggerEventOrder = newOrder,
            eventsById = eventsById,
            referencedByEventId = reverse,
            dirtyEventCount = dirtyCount,
            invalidEventCount = invalidCount,
            lastDelta = EditorGraphDelta(
                fromVersion = current.version,
                toVersion = current.version + 1L,
                addedEventIds = addedIds,
                removedEventIds = removedIds,
                updatedEventIds = updatedIds,
                orderChanged = orderChanged,
                recomputedNodes = addedIds.size + updatedIds.size,
                reusedNodes = reused,
            ),
        )
        _snapshot = next
        return next
    }

    /**
     * Reorders screen events by [Identifier], recomputing ONLY the nodes whose priority changed.
     */
    fun reorderScreenEvents(newOrder: List<Identifier>): EditorProjectionSnapshot {
        val current = snapshot
        if (newOrder == current.screenEventOrder) return current
        require(newOrder.size == current.screenEventOrder.size && newOrder.toSet() == current.screenEventOrder.toSet()) {
            "Reorder IDs must be a permutation of the current screen events"
        }

        val oldPositions = HashMap<Identifier, Int>(current.screenEventOrder.size)
        for ((idx, id) in current.screenEventOrder.withIndex()) oldPositions[id] = idx

        var newEventsById: Map<Identifier, EventProjectionNode> = current.eventsById
        val updatedIds = HashSet<Identifier>()
        var dirtyDelta = 0
        var reused = current.triggerEventOrder.size

        for ((index, id) in newOrder.withIndex()) {
            val node = checkNotNull(current.eventsById[id])
            if (oldPositions[id] != index) {
                val updatedEvent = (node.event as ScreenEvent).copy(priority = index)
                val updatedNode = node.copy(
                    priority = index,
                    event = updatedEvent,
                    isDirty = referenceEventsById[id] != updatedEvent,
                    revision = current.version + 1L,
                )
                dirtyDelta += (if (updatedNode.isDirty) 1 else 0) - (if (node.isDirty) 1 else 0)
                newEventsById = PersistentOverlayMap.put(newEventsById, id, updatedNode)
                updatedIds.add(id)
            } else {
                reused++
            }
        }

        val structureDirty = newOrder != referenceScreenOrder || current.triggerEventOrder != referenceTriggerOrder
        val delta = EditorGraphDelta(
            fromVersion = current.version,
            toVersion = current.version + 1L,
            addedEventIds = emptySet(),
            removedEventIds = emptySet(),
            updatedEventIds = updatedIds,
            orderChanged = true,
            recomputedNodes = updatedIds.size,
            reusedNodes = reused,
        )

        val next = EditorProjectionSnapshot(
            version = current.version + 1L,
            scenario = current.scenario,
            scenarioValid = current.scenarioValid,
            scenarioDirty = current.scenarioDirty,
            structureDirty = structureDirty,
            screenEventOrder = newOrder.toList(),
            triggerEventOrder = current.triggerEventOrder,
            eventsById = newEventsById,
            referencedByEventId = current.referencedByEventId,
            dirtyEventCount = current.dirtyEventCount + dirtyDelta,
            invalidEventCount = current.invalidEventCount,
            lastDelta = delta,
        )
        _snapshot = next
        return next
    }

    /**
     * Deletes [eventId] and cleans up dangling [ToggleEvent] references using the inverted
     * adjacency index — patching ONLY events that actually reference [eventId].
     */
    fun deleteEvent(eventId: Identifier): EditorProjectionSnapshot {
        val current = snapshot
        val removed = current.eventsById[eventId] ?: return current

        var newEventsById: Map<Identifier, EventProjectionNode> = PersistentOverlayMap.remove(current.eventsById, eventId)

        var dirtyDelta = if (removed.isDirty) -1 else 0
        var invalidDelta = if (!removed.isValid) -1 else 0
        var reverse = updateReverseIndex(
            base = current.referencedByEventId,
            sourceEventId = eventId,
            oldTargets = removed.outgoingToggleTargets,
            newTargets = emptySet(),
        )

        val updatedIds = HashSet<Identifier>()
        val directReferrers = current.referencedByEventId[eventId].orEmpty().toList()
        for (referrerId in directReferrers) {
            if (referrerId == eventId) continue
            val refNode = newEventsById[referrerId] ?: continue
            val cleanedEvent = stripToggleTarget(refNode.event, eventId)
            val newNode = buildNode(
                event = cleanedEvent,
                priority = refNode.priority,
                reference = referenceEventsById[referrerId],
                revision = current.version + 1L,
            )
            dirtyDelta += (if (newNode.isDirty) 1 else 0) - (if (refNode.isDirty) 1 else 0)
            invalidDelta += (if (!newNode.isValid) 1 else 0) - (if (!refNode.isValid) 1 else 0)
            newEventsById = PersistentOverlayMap.put(newEventsById, referrerId, newNode)
            updatedIds.add(referrerId)
            reverse = updateReverseIndex(
                base = reverse,
                sourceEventId = referrerId,
                oldTargets = refNode.outgoingToggleTargets,
                newTargets = newNode.outgoingToggleTargets,
            )
        }

        val newScreenOrder = if (removed.isScreenEvent) {
            current.screenEventOrder.filter { it != eventId }
        } else {
            current.screenEventOrder
        }
        val newTriggerOrder = if (!removed.isScreenEvent) {
            current.triggerEventOrder.filter { it != eventId }
        } else {
            current.triggerEventOrder
        }

        // Normalize priorities for surviving screen events so subsequent inserts never duplicate priorities.
        if (removed.isScreenEvent) {
            for ((index, survivingId) in newScreenOrder.withIndex()) {
                val node = newEventsById[survivingId] ?: continue
                if (node.priority != index || (node.event as? ScreenEvent)?.priority != index) {
                    val updatedEvent = (node.event as ScreenEvent).copy(priority = index)
                    val updatedNode = node.copy(
                        priority = index,
                        event = updatedEvent,
                        isDirty = referenceEventsById[survivingId] != updatedEvent,
                        revision = current.version + 1L,
                    )
                    dirtyDelta += (if (updatedNode.isDirty) 1 else 0) - (if (node.isDirty) 1 else 0)
                    newEventsById = PersistentOverlayMap.put(newEventsById, survivingId, updatedNode)
                    updatedIds.add(survivingId)
                }
            }
        }

        val delta = EditorGraphDelta(
            fromVersion = current.version,
            toVersion = current.version + 1L,
            addedEventIds = emptySet(),
            removedEventIds = setOf(eventId),
            updatedEventIds = updatedIds,
            orderChanged = true,
            recomputedNodes = updatedIds.size,
            reusedNodes = newEventsById.size - updatedIds.size,
        )

        val next = EditorProjectionSnapshot(
            version = current.version + 1L,
            scenario = current.scenario,
            scenarioValid = current.scenarioValid,
            scenarioDirty = current.scenarioDirty,
            structureDirty = newScreenOrder != referenceScreenOrder || newTriggerOrder != referenceTriggerOrder,
            screenEventOrder = newScreenOrder,
            triggerEventOrder = newTriggerOrder,
            eventsById = newEventsById,
            referencedByEventId = reverse,
            dirtyEventCount = current.dirtyEventCount + dirtyDelta,
            invalidEventCount = current.invalidEventCount + invalidDelta,
            lastDelta = delta,
        )
        _snapshot = next
        return next
    }

    /** Updates the scenario metadata (including folders) in O(1) without touching a single event node. */
    fun updateScenario(scenario: Scenario): EditorProjectionSnapshot {
        val current = snapshot
        val ref = referenceScenario ?: return current
        val next = EditorProjectionSnapshot(
            version = current.version + 1L,
            scenario = scenario,
            scenarioValid = scenario.name.isNotBlank(),
            scenarioDirty = scenario != ref,
            structureDirty = current.structureDirty,
            screenEventOrder = current.screenEventOrder,
            triggerEventOrder = current.triggerEventOrder,
            eventsById = current.eventsById,
            referencedByEventId = current.referencedByEventId,
            dirtyEventCount = current.dirtyEventCount,
            invalidEventCount = current.invalidEventCount,
            lastDelta = EditorGraphDelta(
                fromVersion = current.version,
                toVersion = current.version + 1L,
                addedEventIds = emptySet(),
                removedEventIds = emptySet(),
                updatedEventIds = emptySet(),
                orderChanged = false,
                recomputedNodes = 0,
                reusedNodes = current.eventsById.size,
            ),
        )
        _snapshot = next
        return next
    }

    /** Convenience rename helper delegating to [updateScenario]. */
    fun updateScenarioName(name: String): EditorProjectionSnapshot =
        updateScenario(snapshot.scenario.copy(name = name))

    /** Resets the reference baseline to the current snapshot after a commit. */
    fun markCommitted(): EditorProjectionSnapshot {
        val current = snapshot
        val newRefEvents = HashMap<Identifier, Event>(current.eventsById.size)
        val cleanNodes = HashMap<Identifier, EventProjectionNode>(current.eventsById.size)
        for ((id, node) in current.eventsById) {
            newRefEvents[id] = node.event
            cleanNodes[id] = if (node.isDirty) node.copy(isDirty = false) else node
        }
        referenceScenario = current.scenario
        referenceEventsById = newRefEvents
        referenceScreenOrder = current.screenEventOrder
        referenceTriggerOrder = current.triggerEventOrder

        val next = EditorProjectionSnapshot(
            version = current.version + 1L,
            scenario = current.scenario,
            scenarioValid = current.scenarioValid,
            scenarioDirty = false,
            structureDirty = false,
            screenEventOrder = current.screenEventOrder,
            triggerEventOrder = current.triggerEventOrder,
            eventsById = cleanNodes,
            referencedByEventId = current.referencedByEventId,
            dirtyEventCount = 0,
            invalidEventCount = current.invalidEventCount,
            lastDelta = null,
        )
        _snapshot = next
        return next
    }

    /** Discards all uncommitted edits by restoring the exact reference snapshot (including folders). */
    fun discardDraft(): EditorProjectionSnapshot {
        val refScenario = checkNotNull(referenceScenario)
        val screens = referenceScreenOrder.mapNotNull { referenceEventsById[it] as? ScreenEvent }
        val triggers = referenceTriggerOrder.mapNotNull { referenceEventsById[it] as? TriggerEvent }
        return load(refScenario, screens, triggers)
    }

    private fun buildNode(
        event: Event,
        priority: Int,
        reference: Event?,
        revision: Long,
    ): EventProjectionNode {
        val toggleTargets = extractToggleTargets(event.actions)
        val previewRefs = extractPreviewRefs(event.conditions)
        return EventProjectionNode(
            eventId = event.id,
            isScreenEvent = event is ScreenEvent,
            priority = priority,
            event = event,
            isValid = event.isComplete(),
            isDirty = reference == null || reference != event,
            outgoingToggleTargets = toggleTargets,
            previewRefs = previewRefs,
            revision = revision,
        )
    }

    private fun extractToggleTargets(actions: List<Action>): Set<Identifier> {
        var targets: MutableSet<Identifier>? = null
        for (action in actions) {
            if (action is ToggleEvent && !action.toggleAll) {
                for (toggle in action.eventToggles) {
                    val targetId = toggle.targetEventId ?: continue
                    if (targets == null) targets = HashSet(4)
                    targets.add(targetId)
                }
            }
        }
        return targets ?: emptySet()
    }

    private fun extractPreviewRefs(conditions: List<Condition>): List<ConditionPreviewRef> {
        if (conditions.isEmpty()) return emptyList()
        return ArrayList<ConditionPreviewRef>(conditions.size).apply {
            for (condition in conditions) {
                if (condition is ScreenCondition.Image) {
                    add(
                        ConditionPreviewRef(
                            conditionId = condition.id,
                            assetKey = condition.path,
                            fullWidth = condition.area.width(),
                            fullHeight = condition.area.height(),
                            rotationDeg = 0,
                            isImage = true,
                        )
                    )
                } else {
                    add(
                        ConditionPreviewRef(
                            conditionId = condition.id,
                            assetKey = null,
                            fullWidth = 0,
                            fullHeight = 0,
                            rotationDeg = 0,
                            isImage = false,
                        )
                    )
                }
            }
        }
    }

    private fun stripToggleTarget(event: Event, targetEventId: Identifier): Event {
        val newActions = event.actions.map { action ->
            if (action is ToggleEvent && !action.toggleAll) {
                val filtered = action.eventToggles.filter { it.targetEventId != targetEventId }
                if (filtered.size == action.eventToggles.size) action
                else action.copy(eventToggles = filtered)
            } else {
                action
            }
        }
        return when (event) {
            is ScreenEvent -> event.copy(actions = newActions)
            is TriggerEvent -> event.copy(actions = newActions)
        }
    }

    private fun addReverseRefs(
        index: MutableMap<Identifier, MutableSet<Identifier>>,
        sourceEventId: Identifier,
        targets: Set<Identifier>,
    ) {
        for (target in targets) {
            index.getOrPut(target) { HashSet() }.add(sourceEventId)
        }
    }

    private fun freezeReverseIndex(
        index: Map<Identifier, MutableSet<Identifier>>,
    ): Map<Identifier, Set<Identifier>> {
        if (index.isEmpty()) return emptyMap()
        val frozen = HashMap<Identifier, Set<Identifier>>(index.size)
        for ((target, referrers) in index) {
            frozen[target] = referrers.toSet()
        }
        return frozen
    }

    private fun updateReverseIndex(
        base: Map<Identifier, Set<Identifier>>,
        sourceEventId: Identifier,
        oldTargets: Set<Identifier>,
        newTargets: Set<Identifier>,
    ): Map<Identifier, Set<Identifier>> {
        if (oldTargets == newTargets) return base
        val copy = HashMap(base)
        for (removed in oldTargets) {
            if (removed !in newTargets) {
                val current = copy[removed] ?: continue
                val next = current - sourceEventId
                if (next.isEmpty()) copy.remove(removed) else copy[removed] = next
            }
        }
        for (added in newTargets) {
            if (added !in oldTargets) {
                val current = copy[added]
                copy[added] = if (current == null) setOf(sourceEventId) else current + sourceEventId
            }
        }
        return copy
    }
}
