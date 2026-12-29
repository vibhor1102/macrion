package io.github.vibhor1102.macrion.feature.smart.config.data.incremental

import android.graphics.Rect
import android.os.Build
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.EXACT
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.EventToggle
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.feature.smart.config.data.ScenarioEditor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.system.measureNanoTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class IncrementalEditorProjectionTest {

    private fun makeScenario(id: Long = 1L, name: String = "Large Scenario"): Scenario = Scenario(
        id = Identifier(databaseId = id),
        name = name,
        detectionQuality = 1200,
    )

    private fun makeScreenEvent(
        id: Long,
        priority: Int,
        scenarioId: Long = 1L,
        toggleTargetIds: List<Long> = emptyList(),
        name: String = "Event $id",
    ): ScreenEvent {
        val eventId = Identifier(databaseId = id)
        val conditions = listOf(
            ScreenCondition.Image(
                id = Identifier(databaseId = id * 100),
                eventId = eventId,
                name = "Cond $id",
                path = "vault:asset_${id % 15}",
                area = Rect(0, 0, 200, 200),
                threshold = 10,
                detectionType = EXACT,
                shouldBeDetected = true,
                priority = 0,
            )
        )
        val actions = buildList {
            add(Pause(id = Identifier(databaseId = id * 100 + 1), eventId = eventId, name = "Wait", pauseDuration = 100L, priority = 0))
            if (toggleTargetIds.isNotEmpty()) {
                add(
                    ToggleEvent(
                        id = Identifier(databaseId = id * 100 + 2),
                        eventId = eventId,
                        name = "Toggle",
                        toggleAll = false,
                        priority = 1,
                        eventToggles = toggleTargetIds.mapIndexed { idx, target ->
                            EventToggle(
                                id = Identifier(databaseId = id * 1000 + idx),
                                actionId = Identifier(databaseId = id * 100 + 2),
                                targetEventId = Identifier(databaseId = target),
                                toggleType = ToggleEvent.ToggleType.ENABLE,
                            )
                        },
                    )
                )
            }
        }
        return ScreenEvent(
            id = eventId,
            scenarioId = Identifier(databaseId = scenarioId),
            name = name,
            conditionOperator = AND,
            priority = priority,
            conditions = conditions,
            actions = actions,
            keepDetecting = false,
            cooldownMs = 0L,
        )
    }

    @Test
    fun structuralSharingAndIncrementalDeltaParity() {
        val scenario = makeScenario()
        val events = (1L..50L).map { idx ->
            val targets = if (idx == 1L) listOf(10L, 11L) else emptyList()
            makeScreenEvent(id = idx, priority = (idx - 1).toInt(), toggleTargetIds = targets)
        }

        val session = IncrementalEditorSession()
        val v1 = session.load(scenario, events, emptyList())
        assertFalse(v1.hasChanged)
        assertTrue(v1.canSave)
        assertTrue(v1.isEventReferenced(10L))
        assertFalse(v1.isEventReferenced(20L))

        // Single-event edit reuses 49/50 nodes by exact reference.
        val edited = events[25].copy(name = "Renamed Event 26")
        val v2 = session.upsertEvent(edited)
        assertTrue(v2.hasChanged)
        assertTrue(v2.canSave)
        assertEquals(1, v2.lastDelta?.recomputedNodes)
        assertEquals(49, v2.lastDelta?.reusedNodes)
        assertSame(v1.eventsById[1L], v2.eventsById[1L])
        assertSame(v1.eventsById[10L], v2.eventsById[10L])

        // Renaming to blank marks invalid in O(1); reverting restores clean state.
        val v3 = session.upsertEvent(events[25].copy(name = ""))
        assertFalse(v3.canSave)
        assertEquals(1, v3.invalidEventCount)
        val v4 = session.upsertEvent(events[25])
        assertTrue(v4.canSave)
        assertFalse(v4.hasChanged)

        // Deleting event 10 cleans up ONLY event 1 (its referrer) and reuses the remaining 48 nodes.
        val v5 = session.deleteEvent(10L)
        assertEquals(1, v5.lastDelta?.recomputedNodes)
        assertEquals(48, v5.lastDelta?.reusedNodes)
        assertFalse(v5.isEventReferenced(10L))
        assertTrue(v5.isEventReferenced(11L))
        val toggle = (v5.eventsById[1L]!!.event.actions[1] as ToggleEvent)
        assertEquals(listOf(11L), toggle.eventToggles.map { it.targetEventId?.databaseId })

        // Reorder swaps only 2 adjacent items -> only 2 nodes recomputed!
        val swappedOrder = v5.screenEventOrder.toMutableList().apply {
            val tmp = this[0]
            this[0] = this[1]
            this[1] = tmp
        }
        val v6 = session.reorderScreenEvents(swappedOrder)
        assertEquals(2, v6.lastDelta?.recomputedNodes)
        assertEquals(47, v6.lastDelta?.reusedNodes)

        // Discard restores clean initial state.
        val discarded = session.discardDraft()
        assertFalse(discarded.hasChanged)
        assertEquals(50, discarded.screenEventOrder.size)
    }

    @Test
    fun matchedBenchmarkLegacyEditorVsIncrementalProjection() {
        val sizes = listOf(50, 120, 250, 500)
        val editCount = 100
        println("=== INCREMENTAL EDITOR PROJECTION BENCHMARK (100 single-event edits + 100 ref checks) ===")
        for (size in sizes) {
            val scenario = makeScenario()
            val events = (1L..size.toLong()).map { idx ->
                val targets = if (idx % 10L == 0L && idx > 1L) listOf(idx - 1L) else emptyList()
                makeScreenEvent(id = idx, priority = (idx - 1).toInt(), toggleTargetIds = targets)
            }

            // Legacy baseline mirroring ListEditor + ScenarioEditor + EditionState:
            // full list copy, withPriority mapIndexed, full ref != edit compare, full isComplete scan,
            // full sortedByPriority(), and O(N) isReferenced scan.
            val legacyEditor = ScenarioEditor()
            legacyEditor.startEdition(scenario, events, emptyList(), emptyList())
            val targetEvent = events[size / 2]
            legacyEditor.startEventEdition(targetEvent)

            val legacyNs = measureNanoTime {
                var currentList = events
                for (i in 0 until editCount) {
                    val updated = targetEvent.copy(name = "Edited $i")
                    // ListEditor.upsertEditedItem + updateList(mapIndexed(withPriority))
                    val next = currentList.mapIndexed { idx, ev ->
                        val item = if (ev.id == updated.id) updated else ev
                        item.copy(priority = idx)
                    }
                    // ListEditor.listState: ref != edit + itemCanBeSaved over all N items
                    val hasChanged = events != next
                    var canSave = true
                    for (item in next) {
                        if (!item.isComplete()) canSave = false
                    }
                    // EditionState.editedScreenEventsState: sortedByPriority().toList()
                    val sorted = next.sortedBy { it.priority }.toList()
                    // ScenarioEditor.isReferenced: linear scan across all events & actions
                    val isRef = sorted.any { other ->
                        other.id != updated.id && other.actions.any { act ->
                            act is ToggleEvent && !act.toggleAll && act.eventToggles.any { it.targetEventId == updated.id }
                        }
                    }
                    check(hasChanged && canSave || !isRef)
                    currentList = next
                }
            }

            // Prototype: IncrementalEditorSession
            val session = IncrementalEditorSession()
            session.load(scenario, events, emptyList())
            var totalRecomputed = 0L
            var totalReused = 0L

            val incNs = measureNanoTime {
                for (i in 0 until editCount) {
                    val updated = targetEvent.copy(name = "Edited $i")
                    val snap = session.upsertEvent(updated)
                    val hasChanged = snap.hasChanged
                    val canSave = snap.canSave
                    val isRef = snap.isEventReferenced(updated.id.databaseId)
                    check(hasChanged && canSave || !isRef)
                    totalRecomputed += snap.lastDelta?.recomputedNodes ?: 0
                    totalReused += snap.lastDelta?.reusedNodes ?: 0
                }
            }

            val legacyMs = legacyNs / 1e6
            val incMs = incNs / 1e6
            val speedup = legacyNs.toDouble() / incNs.coerceAtLeast(1L).toDouble()
            println("N=%3d | legacy=%.2f ms (nodes=%d) | incremental=%.2f ms (recomputed=%d, reused=%d) | speedup=%.1fx".format(
                size, legacyMs, size * editCount, incMs, totalRecomputed, totalReused, speedup,
            ))

            assertEquals(editCount.toLong(), totalRecomputed)
            assertEquals((size - 1).toLong() * editCount, totalReused)
        }
    }

    @Test
    fun scenarioEditorIntegrationLifecycleAndCascade() {
        val scenario = makeScenario(name = "Integrated")
        val events = (1L..20L).map { idx ->
            val targets = if (idx == 1L) listOf(5L, 6L) else emptyList()
            makeScreenEvent(id = idx, priority = (idx - 1).toInt(), toggleTargetIds = targets)
        }

        val editor = ScenarioEditor(useIncrementalProjection = true)
        editor.startEdition(scenario, events, emptyList(), emptyList())
        val initialSnap = checkNotNull(editor.projectionSnapshot.value)
        assertEquals(20, initialSnap.screenEventOrder.size)
        assertTrue(editor.isReferenced(events[4])) // event 5 referenced by event 1
        assertFalse(editor.isReferenced(events[9])) // event 10 unreferenced

        // Rename scenario updates projection in O(1) without touching event nodes.
        editor.updateEditedScenario(scenario.copy(name = "Renamed Scenario"))
        val renamedSnap = checkNotNull(editor.projectionSnapshot.value)
        assertEquals("Renamed Scenario", renamedSnap.scenarioName)
        assertEquals(0, renamedSnap.lastDelta?.recomputedNodes)
        assertSame(initialSnap.eventsById[1L], renamedSnap.eventsById[1L])

        // Edit one event via real ScenarioEditor mutation path.
        assertTrue(editor.startEventEdition(events[10]))
        editor.updateEditedEvent(events[10].copy(name = "Updated 11"))
        editor.upsertEditedEvent()
        val editedSnap = checkNotNull(editor.projectionSnapshot.value)
        assertEquals(1, editedSnap.lastDelta?.recomputedNodes)
        assertEquals("Updated 11", editedSnap.eventsById[11L]?.event?.name)

        // Delete referenced event 5 cascades ToggleEvent cleanup on event 1 via inverted index.
        editor.deleteEvent(events[4])
        val deletedSnap = checkNotNull(editor.projectionSnapshot.value)
        assertFalse(editor.isReferenced(events[4]))
        assertTrue(editor.isReferenced(events[5]))
        assertEquals(19, deletedSnap.screenEventOrder.size)

        // Reorder first two events via real ScenarioEditor path.
        val currentScreen = editor.getScreenEvents()
        val swapped = currentScreen.toMutableList().apply {
            val tmp = this[0]
            this[0] = this[1]
            this[1] = tmp
        }
        editor.updateImageEventsOrder(swapped)
        val reorderedSnap = checkNotNull(editor.projectionSnapshot.value)
        assertEquals(2, reorderedSnap.lastDelta?.recomputedNodes)
        assertEquals(listOf(2L, 1L), reorderedSnap.screenEventOrder.take(2))

        // stopEdition releases all retained projection state.
        editor.stopEdition()
        assertEquals(null, editor.projectionSnapshot.value)
    }

    @Test
    fun longEditingSessionOverlayDepthRemainsBounded() {
        val scenario = makeScenario(name = "Long Session")
        val events = (1L..250L).map { idx ->
            val targets = if (idx % 25L == 0L && idx > 1L) listOf(idx - 1L) else emptyList()
            makeScreenEvent(id = idx, priority = (idx - 1).toInt(), toggleTargetIds = targets)
        }
        val session = IncrementalEditorSession()
        session.load(scenario, events, emptyList())

        var maxDepthObserved = 0
        for (step in 1..1000) {
            val targetIdx = step % events.size
            val updated = events[targetIdx].copy(name = "Step $step")
            session.upsertEvent(updated)
            val depth = session.currentOverlayDepth()
            if (depth > maxDepthObserved) maxDepthObserved = depth
            assertTrue("Overlay depth exceeded bound: $depth at step $step", depth <= 32)
        }
        val finalSnap = session.snapshot
        assertEquals(250, finalSnap.eventsById.size)
        assertTrue(finalSnap.hasChanged)
        assertTrue(finalSnap.canSave)
        assertTrue(finalSnap.isEventReferenced(24L))
        assertEquals(1001L, finalSnap.version)
        println("=== LONG SESSION OVERLAY BOUND: 1000 edits on N=250 | maxOverlayDepth=$maxDepthObserved (limit=32) ===")
    }
}
