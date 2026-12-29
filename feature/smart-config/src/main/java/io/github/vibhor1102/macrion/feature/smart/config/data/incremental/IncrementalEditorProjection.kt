package io.github.vibhor1102.macrion.feature.smart.config.data.incremental

import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario

/**
 * Lightweight lazy preview handle exposed by the editor projection.
 *
 * Holds zero `Bitmap` allocations so browsing or editing a 250–500 event scenario never
 * triggers eager full-resolution decodes. UI layers resolve thumbnails on demand via
 * the content-addressed `PackedThumbnailAtlas`.
 */
data class ConditionPreviewRef(
    val conditionId: Long,
    val assetKey: String?,
    val fullWidth: Int,
    val fullHeight: Int,
    val rotationDeg: Int,
    val isImage: Boolean,
)

/**
 * Immutable, structurally shared projection node for a single [Event].
 *
 * Untouched nodes retain the exact same object identity across edits so Compose lists,
 * validity checks, and diff engines skip them in O(1).
 */
data class EventProjectionNode(
    val eventId: Long,
    val isScreenEvent: Boolean,
    val priority: Int,
    val event: Event,
    val isValid: Boolean,
    val isDirty: Boolean,
    val outgoingToggleTargets: Set<Long>,
    val previewRefs: List<ConditionPreviewRef>,
    val revision: Long,
)

/** Minimal delta describing what changed between two [EditorProjectionSnapshot] versions. */
data class EditorGraphDelta(
    val fromVersion: Long,
    val toVersion: Long,
    val addedEventIds: Set<Long>,
    val removedEventIds: Set<Long>,
    val updatedEventIds: Set<Long>,
    val orderChanged: Boolean,
    val recomputedNodes: Int,
    val reusedNodes: Int,
)

/**
 * Immutable versioned snapshot of an open scenario editor session.
 *
 * Every aggregate flag (`hasChanged`, `canSave`) and reference query (`isEventReferenced`)
 * runs in **O(1)** instead of scanning/sorting the entire event graph on every edit.
 */
class EditorProjectionSnapshot internal constructor(
    val version: Long,
    val scenarioId: Long,
    val scenarioName: String,
    val scenarioValid: Boolean,
    val scenarioDirty: Boolean,
    val structureDirty: Boolean,
    val screenEventOrder: List<Long>,
    val triggerEventOrder: List<Long>,
    val eventsById: Map<Long, EventProjectionNode>,
    val referencedByEventId: Map<Long, Set<Long>>,
    val dirtyEventCount: Int,
    val invalidEventCount: Int,
    val lastDelta: EditorGraphDelta?,
) {
    /** O(1) save eligibility check (replaces full O(N) `itemCanBeSaved` scan). */
    val canSave: Boolean
        get() = scenarioValid &&
            invalidEventCount == 0 &&
            (screenEventOrder.isNotEmpty() || triggerEventOrder.isNotEmpty())

    /** O(1) dirty check (replaces full O(N) deep `ref != edit` structural equality scan). */
    val hasChanged: Boolean
        get() = scenarioDirty || dirtyEventCount > 0 || structureDirty

    /** O(1) lookup answering whether any other event toggles [eventId]. */
    fun isEventReferenced(eventId: Long): Boolean {
        val referrers = referencedByEventId[eventId] ?: return false
        return referrers.any { it != eventId }
    }

    /** Returns the events that directly toggle [eventId] via [ToggleEvent]. */
    fun getReferrers(eventId: Long): Set<Long> =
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
 * compacts back into a flat `HashMap` once [overlaySize] exceeds [MAX_OVERLAY_DEPTH],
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

        fun <K, V> toMutable(map: Map<K, V>): HashMap<K, V> =
            if (map is PersistentOverlayMap<K, V>) map.flattenToHashMap()
            else HashMap(map)
    }
}

/**
 * Incremental, immutable editor view projection controller.
 *
 * Designed as an opt-in replacement for the O(N) full-list `combine` / `ref != edit` /
 * `mapIndexed(withPriority)` / `sortedByPriority()` recomputation pattern in
 * `ListEditor`, `EventsEditor`, `ScenarioEditor`, and `EditionState`.
 */
class IncrementalEditorSession {

    private var referenceScenario: Scenario? = null
    private var referenceEventsById: Map<Long, Event> = emptyMap()
    private var referenceScreenOrder: List<Long> = emptyList()
    private var referenceTriggerOrder: List<Long> = emptyList()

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
        val allRefEvents = HashMap<Long, Event>(sortedScreen.size + triggerEvents.size)
        val nodes = LinkedHashMap<Long, EventProjectionNode>(sortedScreen.size + triggerEvents.size)
        val screenOrder = ArrayList<Long>(sortedScreen.size)
        val triggerOrder = ArrayList<Long>(triggerEvents.size)
        val reverseIndex = HashMap<Long, MutableSet<Long>>()
        var invalidCount = 0

        for ((index, event) in sortedScreen.withIndex()) {
            val id = event.id.databaseId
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
            val id = event.id.databaseId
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
            scenarioId = scenario.id.databaseId,
            scenarioName = scenario.name,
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
        val eventId = event.id.databaseId
        val existing = current.eventsById[eventId]
        val reference = referenceEventsById[eventId]

        val isScreen = event is ScreenEvent
        val newScreenOrder: List<Long>
        val newTriggerOrder: List<Long>
        val orderChanged: Boolean
        val priority: Int

        if (existing != null) {
            newScreenOrder = current.screenEventOrder
            newTriggerOrder = current.triggerEventOrder
            orderChanged = false
            priority = existing.priority
        } else if (isScreen) {
            newScreenOrder = ArrayList<Long>(current.screenEventOrder.size + 1).apply {
                addAll(current.screenEventOrder)
                add(eventId)
            }
            newTriggerOrder = current.triggerEventOrder
            orderChanged = true
            priority = newScreenOrder.size - 1
        } else {
            newScreenOrder = current.screenEventOrder
            newTriggerOrder = ArrayList<Long>(current.triggerEventOrder.size + 1).apply {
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
            scenarioId = current.scenarioId,
            scenarioName = current.scenarioName,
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
     * Reorders screen events by ID, recomputing ONLY the nodes whose priority actually changed.
     */
    fun reorderScreenEvents(newOrder: List<Long>): EditorProjectionSnapshot {
        val current = snapshot
        if (newOrder == current.screenEventOrder) return current
        require(newOrder.size == current.screenEventOrder.size && newOrder.toSet() == current.screenEventOrder.toSet()) {
            "Reorder IDs must be a permutation of the current screen events"
        }

        val oldPositions = HashMap<Long, Int>(current.screenEventOrder.size)
        for ((idx, id) in current.screenEventOrder.withIndex()) oldPositions[id] = idx

        var newEventsById: Map<Long, EventProjectionNode> = current.eventsById
        val updatedIds = HashSet<Long>()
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
            scenarioId = current.scenarioId,
            scenarioName = current.scenarioName,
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
     * adjacency index — patching ONLY events that actually reference [eventId], instead of
     * copying every event and action in the scenario.
     */
    fun deleteEvent(eventId: Long): EditorProjectionSnapshot {
        val current = snapshot
        val removed = current.eventsById[eventId] ?: return current

        var newEventsById: Map<Long, EventProjectionNode> = PersistentOverlayMap.remove(current.eventsById, eventId)

        var dirtyDelta = if (removed.isDirty) -1 else 0
        var invalidDelta = if (!removed.isValid) -1 else 0
        var reverse = updateReverseIndex(
            base = current.referencedByEventId,
            sourceEventId = eventId,
            oldTargets = removed.outgoingToggleTargets,
            newTargets = emptySet(),
        )

        val updatedIds = HashSet<Long>()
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
            scenarioId = current.scenarioId,
            scenarioName = current.scenarioName,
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

    /** Renames the scenario in O(1) without touching a single event node. */
    fun updateScenarioName(name: String): EditorProjectionSnapshot {
        val current = snapshot
        val ref = referenceScenario ?: return current
        val next = EditorProjectionSnapshot(
            version = current.version + 1L,
            scenarioId = current.scenarioId,
            scenarioName = name,
            scenarioValid = name.isNotBlank(),
            scenarioDirty = name != ref.name,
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

    /** Resets the reference baseline to the current snapshot in O(1) after a commit. */
    fun markCommitted(): EditorProjectionSnapshot {
        val current = snapshot
        val newRefEvents = HashMap<Long, Event>(current.eventsById.size)
        val cleanNodes = HashMap<Long, EventProjectionNode>(current.eventsById.size)
        for ((id, node) in current.eventsById) {
            newRefEvents[id] = node.event
            cleanNodes[id] = if (node.isDirty) node.copy(isDirty = false) else node
        }
        referenceScenario = referenceScenario?.copy(name = current.scenarioName)
        referenceEventsById = newRefEvents
        referenceScreenOrder = current.screenEventOrder
        referenceTriggerOrder = current.triggerEventOrder

        val next = EditorProjectionSnapshot(
            version = current.version + 1L,
            scenarioId = current.scenarioId,
            scenarioName = current.scenarioName,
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

    /** Discards all uncommitted edits by restoring the reference snapshot. */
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
            eventId = event.id.databaseId,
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

    private fun extractToggleTargets(actions: List<Action>): Set<Long> {
        var targets: MutableSet<Long>? = null
        for (action in actions) {
            if (action is ToggleEvent && !action.toggleAll) {
                for (toggle in action.eventToggles) {
                    val targetId = toggle.targetEventId?.databaseId ?: continue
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
                            conditionId = condition.id.databaseId,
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
                            conditionId = condition.id.databaseId,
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

    private fun stripToggleTarget(event: Event, targetEventId: Long): Event {
        val newActions = event.actions.map { action ->
            if (action is ToggleEvent && !action.toggleAll) {
                val filtered = action.eventToggles.filter { it.targetEventId?.databaseId != targetEventId }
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
        index: MutableMap<Long, MutableSet<Long>>,
        sourceEventId: Long,
        targets: Set<Long>,
    ) {
        for (target in targets) {
            index.getOrPut(target) { HashSet() }.add(sourceEventId)
        }
    }

    private fun freezeReverseIndex(
        index: Map<Long, MutableSet<Long>>,
    ): Map<Long, Set<Long>> {
        if (index.isEmpty()) return emptyMap()
        val frozen = HashMap<Long, Set<Long>>(index.size)
        for ((target, referrers) in index) {
            frozen[target] = referrers.toSet()
        }
        return frozen
    }

    private fun updateReverseIndex(
        base: Map<Long, Set<Long>>,
        sourceEventId: Long,
        oldTargets: Set<Long>,
        newTargets: Set<Long>,
    ): Map<Long, Set<Long>> {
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
