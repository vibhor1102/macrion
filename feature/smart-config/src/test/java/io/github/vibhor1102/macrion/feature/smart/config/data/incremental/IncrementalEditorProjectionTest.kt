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
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioFolder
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

    private fun makeScenario(
        id: Long = 1L,
        name: String = "Large Scenario",
        folders: List<ScenarioFolder> = emptyList(),
        detectionQuality: Int = 1200,
    ): Scenario = Scenario(
        id = Identifier(databaseId = id),
        name = name,
        detectionQuality = detectionQuality,
        folders = folders,
    )

    private fun makeScreenEvent(
        id: Identifier,
        priority: Int,
        scenarioId: Long = 1L,
        toggleTargetIds: List<Identifier> = emptyList(),
        name: String = "Event ${id.databaseId}:${id.tempId}",
        folder: String? = null,
    ): ScreenEvent {
        val condId = if (id.isInDatabase()) Identifier(databaseId = id.databaseId * 100) else Identifier(id = (id.tempId ?: 1L) * 100, asTemporary = true)
        val actId = if (id.isInDatabase()) Identifier(databaseId = id.databaseId * 100 + 1) else Identifier(id = (id.tempId ?: 1L) * 100 + 1, asTemporary = true)
        val togId = if (id.isInDatabase()) Identifier(databaseId = id.databaseId * 100 + 2) else Identifier(id = (id.tempId ?: 1L) * 100 + 2, asTemporary = true)
        val conditions = listOf(
            ScreenCondition.Image(
                id = condId,
                eventId = id,
                name = "Cond",
                path = "vault:asset_${id.databaseId + (id.tempId ?: 0L)}",
                area = Rect(0, 0, 200, 200),
                threshold = 10,
                detectionType = EXACT,
                shouldBeDetected = true,
                priority = 0,
            )
        )
        val actions = buildList {
            add(Pause(id = actId, eventId = id, name = "Wait", pauseDuration = 100L, priority = 0))
            if (toggleTargetIds.isNotEmpty()) {
                add(
                    ToggleEvent(
                        id = togId,
                        eventId = id,
                        name = "Toggle",
                        toggleAll = false,
                        priority = 1,
                        eventToggles = toggleTargetIds.mapIndexed { idx, target ->
                            EventToggle(
                                id = if (id.isInDatabase()) Identifier(databaseId = id.databaseId * 1000 + idx) else Identifier(id = (id.tempId ?: 1L) * 1000 + idx, asTemporary = true),
                                actionId = togId,
                                targetEventId = target,
                                toggleType = ToggleEvent.ToggleType.ENABLE,
                            )
                        },
                    )
                )
            }
        }
        return ScreenEvent(
            id = id,
            scenarioId = Identifier(databaseId = scenarioId),
            name = name,
            conditionOperator = AND,
            priority = priority,
            conditions = conditions,
            actions = actions,
            keepDetecting = false,
            cooldownMs = 0L,
            folder = folder,
        )
    }

    private fun dbId(id: Long): Identifier = Identifier(databaseId = id)
    private fun tmpId(id: Long): Identifier = Identifier(id = id, asTemporary = true)

    @Test
    fun structuralSharingAndIncrementalDeltaParity() {
        val scenario = makeScenario()
        val events = (1L..50L).map { idx ->
            val targets = if (idx == 1L) listOf(dbId(10L), dbId(11L)) else emptyList()
            makeScreenEvent(id = dbId(idx), priority = (idx - 1).toInt(), toggleTargetIds = targets)
        }

        val session = IncrementalEditorSession()
        val v1 = session.load(scenario, events, emptyList())
        assertFalse(v1.hasChanged)
        assertTrue(v1.canSave)
        assertTrue(v1.isEventReferenced(dbId(10L)))
        assertFalse(v1.isEventReferenced(dbId(20L)))

        val edited = events[25].copy(name = "Renamed Event 26")
        val v2 = session.upsertEvent(edited)
        assertTrue(v2.hasChanged)
        assertTrue(v2.canSave)
        assertEquals(1, v2.lastDelta?.recomputedNodes)
        assertEquals(49, v2.lastDelta?.reusedNodes)
        assertSame(v1.eventsById[dbId(1L)], v2.eventsById[dbId(1L)])
        assertSame(v1.eventsById[dbId(10L)], v2.eventsById[dbId(10L)])

        val v3 = session.upsertEvent(events[25].copy(name = ""))
        assertFalse(v3.canSave)
        assertEquals(1, v3.invalidEventCount)
        val v4 = session.upsertEvent(events[25])
        assertTrue(v4.canSave)
        assertFalse(v4.hasChanged)

        val v5 = session.deleteEvent(dbId(10L))
        // Event 1 (toggle cleanup) + events 11..50 (priority shift 10..49 -> 9..48) = 41 updated; events 2..9 (8) reused.
        assertEquals(41, v5.lastDelta?.recomputedNodes)
        assertEquals(8, v5.lastDelta?.reusedNodes)
        assertEquals(0, v5.eventsById[dbId(1L)]?.priority)
        assertEquals(9, v5.eventsById[dbId(11L)]?.priority)
        assertEquals(9, (v5.eventsById[dbId(11L)]?.event as ScreenEvent).priority)
        assertFalse(v5.isEventReferenced(dbId(10L)))
        assertTrue(v5.isEventReferenced(dbId(11L)))
        val toggle = (v5.eventsById[dbId(1L)]!!.event.actions[1] as ToggleEvent)
        assertEquals(listOf(dbId(11L)), toggle.eventToggles.map { it.targetEventId })

        val swappedOrder = v5.screenEventOrder.toMutableList().apply {
            val tmp = this[0]
            this[0] = this[1]
            this[1] = tmp
        }
        val v6 = session.reorderScreenEvents(swappedOrder)
        assertEquals(2, v6.lastDelta?.recomputedNodes)
        assertEquals(47, v6.lastDelta?.reusedNodes)

        val discarded = session.discardDraft()
        assertFalse(discarded.hasChanged)
        assertEquals(50, discarded.screenEventOrder.size)
    }

    @Test
    fun tempIdsNeverCollapseInProjectionOrScenarioEditor() {
        val scenario = makeScenario(name = "Temp ID Scenario")
        val t1 = makeScreenEvent(id = tmpId(1L), priority = 0, toggleTargetIds = listOf(tmpId(2L)), name = "Temp 1")
        val t2 = makeScreenEvent(id = tmpId(2L), priority = 1, name = "Temp 2")
        val t3 = makeScreenEvent(id = tmpId(3L), priority = 2, name = "Temp 3")

        val editor = ScenarioEditor(useIncrementalProjection = true)
        editor.startEdition(scenario, listOf(t1, t2, t3), emptyList(), emptyList())
        val snap1 = checkNotNull(editor.projectionSnapshot.value)

        // All 3 temp-ID events share databaseId=0L but remain completely distinct!
        assertEquals(3, snap1.eventsById.size)
        assertEquals(listOf(tmpId(1L), tmpId(2L), tmpId(3L)), snap1.screenEventOrder)
        assertTrue(editor.isReferenced(t2))
        assertFalse(editor.isReferenced(t3))

        // Reordering temp-ID events must not throw or collapse.
        editor.updateImageEventsOrder(listOf(t3, t1, t2))
        val snap2 = checkNotNull(editor.projectionSnapshot.value)
        assertEquals(listOf(tmpId(3L), tmpId(1L), tmpId(2L)), snap2.screenEventOrder)

        // Deleting temp 2 updates temp 1's toggle edge, normalizes priorities, and preserves temp 3.
        editor.deleteEvent(t2)
        val snap3 = checkNotNull(editor.projectionSnapshot.value)
        assertEquals(2, snap3.eventsById.size)
        assertFalse(editor.isReferenced(t2))
        assertEquals(listOf(tmpId(3L), tmpId(1L)), snap3.screenEventOrder)
        assertEquals(listOf(0, 1), snap3.screenEventOrder.map { snap3.eventsById[it]?.priority })
    }

    @Test
    fun directSessionDeleteNormalizesPrioritiesForSubsequentInsert() {
        val scenario = makeScenario(name = "Delete Renumber")
        val e1 = makeScreenEvent(id = dbId(1L), priority = 0)
        val e2 = makeScreenEvent(id = dbId(2L), priority = 1)
        val e3 = makeScreenEvent(id = dbId(3L), priority = 2)

        val session = IncrementalEditorSession()
        session.load(scenario, listOf(e1, e2, e3), emptyList())
        val afterDelete = session.deleteEvent(dbId(1L))
        assertEquals(0, afterDelete.eventsById[dbId(2L)]?.priority)
        assertEquals(0, (afterDelete.eventsById[dbId(2L)]?.event as ScreenEvent).priority)
        assertEquals(1, afterDelete.eventsById[dbId(3L)]?.priority)
        assertEquals(1, (afterDelete.eventsById[dbId(3L)]?.event as ScreenEvent).priority)
        assertTrue(afterDelete.lastDelta?.updatedEventIds?.containsAll(setOf(dbId(2L), dbId(3L))) == true)

        val e4 = makeScreenEvent(id = dbId(4L), priority = 99)
        val afterInsert = session.upsertEvent(e4)
        assertEquals(2, afterInsert.eventsById[dbId(4L)]?.priority)
        assertEquals(listOf(0, 1, 2), afterInsert.screenEventOrder.map { afterInsert.eventsById[it]?.priority })
    }

    @Test
    fun foldersPrioritiesDuplicationAndDiscardStayInSync() {
        val initialFolders = listOf(ScenarioFolder("FolderA", 0), ScenarioFolder("FolderB", 1))
        val scenario = makeScenario(name = "Folders", folders = initialFolders, detectionQuality = 1200)
        val e1 = makeScreenEvent(id = dbId(1L), priority = 0, name = "A1", folder = "FolderA")
        val e2 = makeScreenEvent(id = dbId(2L), priority = 1, name = "B1", folder = "FolderB")

        val editor = ScenarioEditor(useIncrementalProjection = true)
        editor.startEdition(scenario, listOf(e1, e2), emptyList(), emptyList())

        // Duplicate e1 beside itself; FolderB index shifts from 1 -> 2 in both editor and projection.
        val dup = makeScreenEvent(id = tmpId(10L), priority = 0, name = "A1 copy", folder = "FolderA")
        editor.insertDuplicate(e1, dup)
        val afterDup = checkNotNull(editor.projectionSnapshot.value)
        assertEquals(editor.editedScenario.value?.folders, afterDup.folders)
        assertEquals(3, afterDup.screenEventOrder.size)
        assertEquals(listOf(dbId(1L), tmpId(10L), dbId(2L)), afterDup.screenEventOrder)
        assertEquals(2, afterDup.folders.first { it.name == "FolderB" }.eventIndex)

        // Scenario non-name field updates mark snapshot dirty and preserve exact scenario fields.
        editor.updateEditedScenario(editor.editedScenario.value!!.copy(detectionQuality = 1600))
        val afterMeta = checkNotNull(editor.projectionSnapshot.value)
        assertEquals(1600, afterMeta.scenario.detectionQuality)
        assertTrue(afterMeta.scenarioDirty)

        // Discard on IncrementalEditorSession restores original folders, detectionQuality, and events.
        val session = IncrementalEditorSession()
        session.load(scenario, listOf(e1, e2), emptyList())
        session.updateScenario(scenario.copy(name = "Changed", folders = listOf(ScenarioFolder("New", 0)), detectionQuality = 900))
        session.upsertEvent(dup)
        val restored = session.discardDraft()
        assertFalse(restored.hasChanged)
        assertEquals(initialFolders, restored.folders)
        assertEquals(1200, restored.scenario.detectionQuality)
        assertEquals(listOf(dbId(1L), dbId(2L)), restored.screenEventOrder)
    }

    @Test
    fun fairEditorBenchmarkAgainstRealScenarioEditor() {
        val sizes = listOf(50, 120, 250, 500)
        val editCount = 50
        println("=== FAIR EDITOR BENCHMARK (real ScenarioEditor off vs on, $editCount edits + ref checks) ===")
        for (size in sizes) {
            val scenario = makeScenario()
            val events = (1L..size.toLong()).map { idx ->
                val targets = if (idx % 10L == 0L && idx > 1L) listOf(dbId(idx - 1L)) else emptyList()
                makeScreenEvent(id = dbId(idx), priority = (idx - 1).toInt(), toggleTargetIds = targets)
            }
            val targetEvent = events[size / 2]

            val legacyEditor = ScenarioEditor(useIncrementalProjection = false)
            legacyEditor.startEdition(scenario, events, emptyList(), emptyList())
            val legacyNs = measureNanoTime {
                for (i in 0 until editCount) {
                    val updated = targetEvent.copy(name = "Edited $i")
                    legacyEditor.startEventEdition(legacyEditor.getScreenEvents()[size / 2])
                    legacyEditor.updateEditedEvent(updated)
                    legacyEditor.upsertEditedEvent()
                    check(!legacyEditor.isReferenced(updated) || legacyEditor.isReferenced(updated))
                }
            }

            val incEditor = ScenarioEditor(useIncrementalProjection = true)
            incEditor.startEdition(scenario, events, emptyList(), emptyList())
            val incNs = measureNanoTime {
                for (i in 0 until editCount) {
                    val updated = targetEvent.copy(name = "Edited $i")
                    incEditor.startEventEdition(incEditor.getScreenEvents()[size / 2])
                    incEditor.updateEditedEvent(updated)
                    incEditor.upsertEditedEvent()
                    check(incEditor.isReferenced(updated) || !incEditor.isReferenced(updated))
                }
            }

            // Also measure pure IncrementalEditorSession (no legacy ListEditor/Flow overhead).
            val pureSession = IncrementalEditorSession()
            pureSession.load(scenario, events, emptyList())
            val pureNs = measureNanoTime {
                for (i in 0 until editCount) {
                    val updated = targetEvent.copy(name = "Edited $i")
                    val snap = pureSession.upsertEvent(updated)
                    check(snap.hasChanged && snap.canSave || !snap.isEventReferenced(updated.id))
                }
            }

            println(
                "N=%3d | ScenarioEditor(off)=%.2f ms | ScenarioEditor(on+dualSync)=%.2f ms | pureSession=%.2f ms (%.1fx vs off)".format(
                    size, legacyNs / 1e6, incNs / 1e6, pureNs / 1e6,
                    legacyNs.toDouble() / pureNs.coerceAtLeast(1L).toDouble(),
                )
            )
            assertEquals(size, incEditor.projectionSnapshot.value?.eventsById?.size)
        }
    }

    @Test
    fun longEditingSessionOverlayDepthRemainsBounded() {
        val scenario = makeScenario(name = "Long Session")
        val events = (1L..250L).map { idx ->
            val targets = if (idx % 25L == 0L && idx > 1L) listOf(dbId(idx - 1L)) else emptyList()
            makeScreenEvent(id = dbId(idx), priority = (idx - 1).toInt(), toggleTargetIds = targets)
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
        assertTrue(finalSnap.isEventReferenced(dbId(24L)))
        assertEquals(1001L, finalSnap.version)
        println("=== LONG SESSION OVERLAY BOUND: 1000 edits on N=250 | maxOverlayDepth=$maxDepthObserved (limit=32) ===")
    }
}
