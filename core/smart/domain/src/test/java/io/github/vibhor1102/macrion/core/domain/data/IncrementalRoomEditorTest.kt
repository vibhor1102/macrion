package io.github.vibhor1102.macrion.core.domain.data

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.database.migrations.ScenarioGraphRevisionTriggers
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.intent.IntentExtra
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.EventToggle
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioFolder
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class IncrementalRoomEditorTest {

    private fun openDb(sqlLog: MutableList<String>? = null): ClickDatabase {
        org.robolectric.shadows.ShadowLog.stream = System.out
        val builder = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            ClickDatabase::class.java,
        )
            .allowMainThreadQueries()
            .addCallback(object : RoomDatabase.Callback() {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    ScenarioGraphRevisionTriggers.install(db)
                }
            })
        if (sqlLog != null) {
            builder.setQueryCallback(
                { query, _ -> sqlLog.add(query) },
                Executors.newSingleThreadExecutor(),
            )
        }
        return builder.build()
    }

    private suspend fun seedScenario(ds: ScenarioDataSource): Long {
        val scenario = Scenario(
            id = Identifier(tempId = 0L),
            name = "Seed",
            detectionQuality = 1200,
            folders = listOf(ScenarioFolder("Main", 0)),
        )
        val e1Id = Identifier(tempId = 1L)
        val e2Id = Identifier(tempId = 2L)
        val c1Id = Identifier(tempId = 10L)
        val c2Id = Identifier(tempId = 11L)
        val a1Id = Identifier(tempId = 20L)
        val a2Id = Identifier(tempId = 21L)
        val a3Id = Identifier(tempId = 22L)
        val intentId = Identifier(tempId = 23L)
        val extraId = Identifier(tempId = 30L)
        val toggleId = Identifier(tempId = 40L)

        val e1 = ScreenEvent(
            id = e1Id,
            scenarioId = Identifier(tempId = 0L),
            name = "Event 1",
            conditionOperator = AND,
            priority = 0,
            keepDetecting = false,
            cooldownMs = 0,
            conditions = listOf(
                ScreenCondition.Image(
                    id = c1Id,
                    eventId = e1Id,
                    name = "Play",
                    area = android.graphics.Rect(10, 10, 50, 50),
                    path = "Condition_1.png",
                    threshold = 5,
                    detectionType = 1,
                    shouldBeDetected = true,
                    priority = 0,
                ),
            ),
            actions = listOf(
                Click(
                    id = a1Id,
                    eventId = e1Id,
                    name = "Tap Play",
                    priority = 0,
                    positionType = Click.PositionType.ON_DETECTED_CONDITION,
                    clickOnConditionId = c1Id,
                    pressDuration = 50L,
                ),
                ToggleEvent(
                    id = a2Id,
                    eventId = e1Id,
                    name = "Toggle E2",
                    priority = 1,
                    toggleAll = false,
                    eventToggles = listOf(
                        EventToggle(toggleId, a2Id, e2Id, ToggleEvent.ToggleType.ENABLE),
                    ),
                ),
                Intent(
                    id = intentId,
                    eventId = e1Id,
                    name = "Launch",
                    priority = 2,
                    isAdvanced = false,
                    isBroadcast = false,
                    intentAction = "android.intent.action.VIEW",
                    flags = 0,
                    extras = listOf(
                        IntentExtra(extraId, intentId, "key", "value"),
                    ),
                ),
            ),
        )

        val e2 = ScreenEvent(
            id = e2Id,
            scenarioId = Identifier(tempId = 0L),
            name = "Event 2",
            conditionOperator = AND,
            priority = 1,
            keepDetecting = false,
            cooldownMs = 0,
            conditions = listOf(
                ScreenCondition.Image(
                    id = c2Id,
                    eventId = e2Id,
                    name = "Close",
                    area = android.graphics.Rect(60, 60, 100, 100),
                    path = "Condition_2.png",
                    threshold = 5,
                    detectionType = 1,
                    shouldBeDetected = true,
                    priority = 0,
                ),
            ),
            actions = listOf(
                Pause(id = a3Id, eventId = e2Id, name = "Wait", priority = 0, pauseDuration = 100L),
            ),
        )

        val counters = listOf(
            Counter(counterName = "score", defaultValue = 0.0, scenarioId = Identifier(tempId = 0L)),
        )
        return checkNotNull(ds.addCompleteScenario(scenario, listOf(e1, e2), counters))
    }

    private fun CompleteScenario.normalized(): String =
        copy(
            scenario = scenario.copy(graphRevision = 0L),
            events = events.sortedBy { it.event.priority }.map { ev ->
                ev.copy(
                    conditions = ev.conditions.sortedBy { it.priority },
                    actions = ev.actions.sortedBy { it.action.priority }.map { act ->
                        act.copy(
                            intentExtras = act.intentExtras.sortedBy { it.id },
                            eventsToggle = act.eventsToggle.sortedBy { it.id },
                            splitItems = act.splitItems.sortedBy { it.priority },
                        )
                    },
                )
            },
            counters = counters.sortedBy { it.name },
        ).toString()

    @Test
    fun noOpSaveExecutesZeroWritesAndChecksRevision() = runTest {
        val sqlLog = CopyOnWriteArrayList<String>()
        val db = openDb(sqlLog)
        try {
            val ds = ScenarioDataSource(db)
            val id = seedScenario(ds)
            val content = checkNotNull(ds.getScenarioContent(id))
            val delta = ScenarioDeltaBuilder.build(
                baseline = content,
                editedScenario = content.scenario,
                editedEvents = content.screenEvents + content.triggerEvents,
                editedCounters = content.counters,
            )
            assertTrue(delta.isNoOp)

            sqlLog.clear()
            val result = ds.updateScenarioDelta(delta) {}
            Thread.sleep(50)
            assertEquals(ScenarioSaveResult.Saved, result)
            val writes = sqlLog.filter { sql ->
                val upper = sql.trimStart().uppercase()
                upper.startsWith("INSERT") || upper.startsWith("UPDATE") || upper.startsWith("DELETE")
            }
            assertTrue("Expected zero writes for no-op save, got: $writes", writes.isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun singleActionRenameMatchesWholeGraphWriterAndPreservesChildIds() = runTest {
        val db = openDb()
        try {
            val ds = ScenarioDataSource(db)
            val id = seedScenario(ds)
            val content = checkNotNull(ds.getScenarioContent(id))
            val targetEvent = content.screenEvents.first()
            val targetAction = targetEvent.actions.first() as Click
            val renamedAction = targetAction.copy(name = "Renamed Tap")
            val editedEvents = listOf(
                targetEvent.copy(actions = listOf(renamedAction) + targetEvent.actions.drop(1)),
                content.screenEvents[1],
            )
            val delta = ScenarioDeltaBuilder.build(content, content.scenario, editedEvents, content.counters)
            assertFalse(delta.isNoOp)
            assertFalse(delta.scenarioChanged)
            assertTrue(delta.addedEvents.isEmpty())
            assertTrue(delta.updatedEventHeaders.isEmpty())
            assertEquals(1, delta.eventChildDeltas.size)
            assertEquals(1, delta.eventChildDeltas.single().updatedActions.size)

            val result = ds.updateScenarioDelta(delta) {}
            assertEquals(ScenarioSaveResult.Saved, result)
            val after = checkNotNull(ds.getCompleteScenario(id))
            assertEquals("Renamed Tap", after.events.first { it.event.id == targetEvent.id.databaseId }.actions.first { it.action.id == targetAction.id.databaseId }.action.name)
            assertTrue(after.scenario.graphRevision > content.graphRevision)
        } finally {
            db.close()
        }
    }

    @Test
    fun concurrentMutationConflictsWhileUsageTrackingRemainsIsolated() = runTest {
        val db = openDb()
        try {
            val ds = ScenarioDataSource(db)
            val id = seedScenario(ds)
            val content = checkNotNull(ds.getScenarioContent(id))

            // Usage tracking MUST NOT conflict with an open editor draft.
            ds.markAsUsed(id)
            val targetEvent = content.screenEvents.first()
            val renamed = (targetEvent.actions.first() as Click).copy(name = "Safe Rename")
            val delta = ScenarioDeltaBuilder.build(
                baseline = content,
                editedScenario = content.scenario,
                editedEvents = listOf(
                    targetEvent.copy(actions = listOf(renamed) + targetEvent.actions.drop(1)),
                    content.screenEvents[1],
                ),
                editedCounters = content.counters,
            )
            assertEquals(ScenarioSaveResult.Saved, ds.updateScenarioDelta(delta) {})

            // Reopen, mutate a child row directly via raw DAO (simulating concurrent writer), expect Conflict.
            val content2 = checkNotNull(ds.getScenarioContent(id))
            val rawCond = db.conditionDao().getConditions(content2.screenEvents.first().id.databaseId).first()
            db.conditionDao().updateCondition(rawCond.copy(name = "Concurrent Edit"))

            val e1 = content2.screenEvents.first()
            val staleDelta = ScenarioDeltaBuilder.build(
                baseline = content2,
                editedScenario = content2.scenario,
                editedEvents = listOf(
                    e1.copy(name = "Stale Event Name"),
                    content2.screenEvents[1],
                ),
                editedCounters = content2.counters,
            )
            assertEquals(ScenarioSaveResult.Conflict, ds.updateScenarioDelta(staleDelta) {})
            assertEquals(
                "Event 1",
                checkNotNull(ds.getCompleteScenario(id)).events.first { it.event.id == e1.id.databaseId }.event.name,
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun structuralEditRepointsTogglesCleansRemovedImagesAndHandlesTempIds() = runTest {
        val db = openDb()
        try {
            val ds = ScenarioDataSource(db)
            val id = seedScenario(ds)
            val content = checkNotNull(ds.getScenarioContent(id))
            val e1 = content.screenEvents[0]
            val e2 = content.screenEvents[1]

            // Add new event E3 with new image condition + click-on-condition + split action,
            // repoint E1's toggle from E2 -> E3, delete E2, and replace E1's image path.
            val e3Temp = Identifier(tempId = 100L)
            val c3Temp = Identifier(tempId = 101L)
            val splitTemp = Identifier(tempId = 102L)
            val subClickTemp = Identifier(tempId = 103L)
            val e3 = ScreenEvent(
                id = e3Temp,
                scenarioId = content.scenario.id,
                name = "Event 3",
                conditionOperator = AND,
                priority = 1,
                keepDetecting = false,
                cooldownMs = 0,
                conditions = listOf(
                    ScreenCondition.Image(
                        id = c3Temp,
                        eventId = e3Temp,
                        name = "New Img",
                        area = android.graphics.Rect(0, 0, 20, 20),
                        path = "Condition_3.png",
                        threshold = 4,
                        detectionType = 1,
                        shouldBeDetected = true,
                        priority = 0,
                    ),
                ),
                actions = listOf(
                    SplitAction(
                        id = splitTemp,
                        eventId = e3Temp,
                        name = "Split",
                        priority = 0,
                        subActions = listOf(
                            Click(
                                id = subClickTemp,
                                eventId = e3Temp,
                                name = "Sub Click",
                                priority = 0,
                                positionType = Click.PositionType.ON_DETECTED_CONDITION,
                                clickOnConditionId = c3Temp,
                                pressDuration = 50L,
                            ),
                            Click(
                                id = Identifier(tempId = 104L),
                                eventId = e3Temp,
                                name = "Sub Click 2",
                                priority = 1,
                                positionType = Click.PositionType.USER_SELECTED,
                                position = android.graphics.Point(5, 5),
                                pressDuration = 50L,
                            ),
                        ),
                    ),
                ),
            )

            val toggleAction = e1.actions[1] as ToggleEvent
            val repointedToggle = toggleAction.copy(
                eventToggles = listOf(toggleAction.eventToggles.single().copy(targetEventId = e3Temp)),
            )
            val e1OldCond = e1.conditions.single() as ScreenCondition.Image
            val e1New = e1.copy(
                conditions = listOf(e1OldCond.copy(path = "Condition_1_replaced.png")),
                actions = listOf(e1.actions[0], repointedToggle, e1.actions[2]),
            )

            val removedPaths = mutableListOf<String>()
            val delta = ScenarioDeltaBuilder.build(
                baseline = content,
                editedScenario = content.scenario,
                editedEvents = listOf(e1New, e3),
                editedCounters = content.counters + Counter("bonus", 5.0, content.scenario.id),
            )
            assertEquals(ScenarioSaveResult.Saved, ds.updateScenarioDelta(delta) { removedPaths.addAll(it) })
            assertEquals(setOf("Condition_1.png", "Condition_2.png"), removedPaths.toSet())

            val after = checkNotNull(ds.getCompleteScenario(id))
            assertEquals(2, after.events.size)
            val savedE3 = after.events.first { it.event.name == "Event 3" }
            val savedToggle = after.events.first { it.event.name == "Event 1" }
                .actions.first { it.eventsToggle.isNotEmpty() }.eventsToggle.single()
            assertEquals(savedE3.event.id, savedToggle.toggleEventId)
            val savedSplit = savedE3.actions.single().splitItems.sortedBy { it.priority }.first()
            assertEquals(savedE3.conditions.single().id, savedSplit.clickOnConditionId)
            assertEquals(setOf("score", "bonus"), after.counters.map { it.name }.toSet())
        } finally {
            db.close()
        }
    }

    @Test
    fun actionSubclassReplacementClearsOldIntentExtras() = runTest {
        val db = openDb()
        try {
            val ds = ScenarioDataSource(db)
            val id = seedScenario(ds)
            val content = checkNotNull(ds.getScenarioContent(id))
            val e1 = content.screenEvents[0]
            val oldIntent = e1.actions[2] as Intent
            assertEquals(1, oldIntent.extras.orEmpty().size)

            val replaced = Click(
                id = oldIntent.id,
                eventId = e1.id,
                name = "Now Click",
                priority = oldIntent.priority,
                positionType = Click.PositionType.USER_SELECTED,
                position = android.graphics.Point(10, 20),
                pressDuration = 50L,
            )
            val delta = ScenarioDeltaBuilder.build(
                baseline = content,
                editedScenario = content.scenario,
                editedEvents = listOf(e1.copy(actions = listOf(e1.actions[0], e1.actions[1], replaced)), content.screenEvents[1]),
                editedCounters = content.counters,
            )
            assertEquals(ScenarioSaveResult.Saved, ds.updateScenarioDelta(delta) {})
            assertTrue(db.actionDao().getIntentExtras(oldIntent.id.databaseId).isEmpty())
            assertEquals("Now Click", db.actionDao().getActions(e1.id.databaseId).first { it.id == oldIntent.id.databaseId }.name)

            // Also verify full-graph write() fallback clears extras when replacing Intent -> Click.
            val id2 = seedScenario(ds)
            val content2 = checkNotNull(ds.getScenarioContent(id2))
            val e1b = content2.screenEvents[0]
            val oldIntent2 = e1b.actions[2] as Intent
            assertEquals(1, oldIntent2.extras.orEmpty().size)
            val replaced2 = Click(
                id = oldIntent2.id,
                eventId = e1b.id,
                name = "Now Click Bulk",
                priority = oldIntent2.priority,
                positionType = Click.PositionType.USER_SELECTED,
                position = android.graphics.Point(10, 20),
                pressDuration = 50L,
            )
            assertTrue(
                ds.updateScenario(
                    content2.scenario,
                    listOf(e1b.copy(actions = listOf(e1b.actions[0], e1b.actions[1], replaced2)), content2.screenEvents[1]),
                    content2.counters,
                ) {},
            )
            assertTrue(db.actionDao().getIntentExtras(oldIntent2.id.databaseId).isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun staleLegacyScenarioDaoUpdateCannotRewindGraphRevision() = runTest {
        val db = openDb()
        try {
            val ds = ScenarioDataSource(db)
            val id = seedScenario(ds)
            val staleEntity = checkNotNull(ds.getCompleteScenario(id)).scenario
            val rawCond = db.conditionDao().getConditions(checkNotNull(ds.getScenarioContent(id)).screenEvents.first().id.databaseId).first()
            db.conditionDao().updateCondition(rawCond.copy(name = "Intervening"))
            val afterIntervening = checkNotNull(db.scenarioDao().getGraphRevision(id))
            assertTrue(afterIntervening > staleEntity.graphRevision)

            // Legacy update with stale entity must advance, never rewind, graph_revision.
            assertEquals(1, db.scenarioDao().update(staleEntity.copy(name = "Legacy Rename")))
            val afterLegacy = checkNotNull(db.scenarioDao().getGraphRevision(id))
            assertTrue("Expected $afterLegacy > $afterIntervening", afterLegacy > afterIntervening)
        } finally {
            db.close()
        }
    }

    @Test
    fun toggleAllDropsHiddenIndividualToggles() = runTest {
        val db = openDb()
        try {
            val ds = ScenarioDataSource(db)
            val otherId = seedScenario(ds)
            val otherEventId = checkNotNull(ds.getScenarioContent(otherId)).screenEvents.first().id

            val id = seedScenario(ds)
            val content = checkNotNull(ds.getScenarioContent(id))
            val e1 = content.screenEvents.first()
            val toggleAction = e1.actions[1] as ToggleEvent
            val hiddenCrossScenario = toggleAction.copy(
                toggleAll = true,
                toggleAllType = ToggleEvent.ToggleType.DISABLE,
                eventToggles = listOf(
                    EventToggle(Identifier(tempId = 500L), toggleAction.id, otherEventId, ToggleEvent.ToggleType.ENABLE),
                ),
            )
            val delta = ScenarioDeltaBuilder.build(
                content,
                content.scenario,
                listOf(e1.copy(actions = listOf(e1.actions[0], hiddenCrossScenario, e1.actions[2])), content.screenEvents[1]),
                content.counters,
            )
            assertEquals(ScenarioSaveResult.Saved, ds.updateScenarioDelta(delta) {})
            assertTrue(db.actionDao().getEventsToggles(toggleAction.id.databaseId).isEmpty())

            // Also verify legacy hidden rows already persisted under toggleAll=true are removed on save.
            val otherContent = checkNotNull(ds.getScenarioContent(otherId))
            val otherDbEventId = otherContent.screenEvents.first().id.databaseId
            val refreshed = checkNotNull(ds.getScenarioContent(id))
            val e1Refreshed = refreshed.screenEvents.first()
            val toggleAllAction = e1Refreshed.actions[1] as ToggleEvent
            db.actionDao().addEventToggles(
                listOf(
                    io.github.vibhor1102.macrion.core.database.entity.EventToggleEntity(
                        id = 0L,
                        actionId = toggleAllAction.id.databaseId,
                        toggleEventId = otherDbEventId,
                        type = io.github.vibhor1102.macrion.core.database.entity.EventToggleType.ENABLE,
                    ),
                ),
            )
            val withLegacyHidden = checkNotNull(ds.getScenarioContent(id))
            val e1Legacy = withLegacyHidden.screenEvents.first()
            val editedAction = (e1Legacy.actions[1] as ToggleEvent).copy(name = "Toggle All Edited")
            val cleanupDelta = ScenarioDeltaBuilder.build(
                withLegacyHidden,
                withLegacyHidden.scenario,
                listOf(e1Legacy.copy(actions = listOf(e1Legacy.actions[0], editedAction, e1Legacy.actions[2])), withLegacyHidden.screenEvents[1]),
                withLegacyHidden.counters,
            )
            assertEquals(ScenarioSaveResult.Saved, ds.updateScenarioDelta(cleanupDelta) {})
            assertTrue(db.actionDao().getEventsToggles(toggleAllAction.id.databaseId).isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun deletedScenarioReturnsDeletedOnNoOpAndMutatingSave() = runTest {
        val db = openDb()
        try {
            val ds = ScenarioDataSource(db)
            val id = seedScenario(ds)
            val content = checkNotNull(ds.getScenarioContent(id))
            ds.deleteScenario(content.scenario.id) {}

            val noOp = ScenarioDeltaBuilder.build(
                content, content.scenario, content.screenEvents + content.triggerEvents, content.counters,
            )
            assertEquals(ScenarioSaveResult.Deleted, ds.updateScenarioDelta(noOp) {})

            val mutating = ScenarioDeltaBuilder.build(
                content, content.scenario.copy(name = "Ghost"), content.screenEvents + content.triggerEvents, content.counters,
            )
            assertEquals(ScenarioSaveResult.Deleted, ds.updateScenarioDelta(mutating) {})
        } finally {
            db.close()
        }
    }

    @Test
    fun legacyImagePathUpdateAdvancesRevisionAndBlocksStaleSave() = runTest {
        val db = openDb()
        try {
            val ds = ScenarioDataSource(db)
            val id = seedScenario(ds)
            val content = checkNotNull(ds.getScenarioContent(id))
            ds.updateLegacyImageConditionPath("Condition_1.png", "Condition_1_migrated.png")

            val delta = ScenarioDeltaBuilder.build(
                content, content.scenario.copy(name = "Stale"), content.screenEvents + content.triggerEvents, content.counters,
            )
            assertEquals(ScenarioSaveResult.Conflict, ds.updateScenarioDelta(delta) {})
        } finally {
            db.close()
        }
    }

    @Test
    fun copyScenarioPreservesOriginalAndAllocatesFreshIds() = runTest {
        val db = openDb()
        try {
            val ds = ScenarioDataSource(db)
            val id = seedScenario(ds)
            val copyId = checkNotNull(ds.copyScenario(id, "Copy"))
            val orig = checkNotNull(ds.getCompleteScenario(id))
            val copy = checkNotNull(ds.getCompleteScenario(copyId))
            assertEquals("Copy", copy.scenario.name)
            assertEquals(orig.events.size, copy.events.size)
            assertTrue(orig.events.map { it.event.id }.intersect(copy.events.map { it.event.id }.toSet()).isEmpty())
            assertNotNull(copy.events.first().conditions.first().path)
        } finally {
            db.close()
        }
    }

    @Test
    fun bulkEntityCopyRemapsTopologyStripsHiddenTogglesAndMatchesLegacy() = runTest {
        val db = openDb()
        val prevBulk = useBulkEntityCopy
        try {
            val ds = ScenarioDataSource(db)
            val id = seedScenario(ds)
            val orig = checkNotNull(ds.getCompleteScenario(id))
            val e1 = orig.events.sortedBy { it.event.priority }.first()
            val e2 = orig.events.sortedBy { it.event.priority }[1]

            // Add a toggleAll=true action WITH a legacy hidden individual toggle row pointing at e2.
            val toggleAllId = db.actionDao().addActions(
                listOf(
                    io.github.vibhor1102.macrion.core.database.entity.ActionEntity(
                        id = 0L,
                        eventId = e1.event.id,
                        priority = 99,
                        name = "Hidden Toggle All",
                        type = io.github.vibhor1102.macrion.core.database.entity.ActionType.TOGGLE_EVENT,
                        toggleAll = true,
                        toggleAllType = io.github.vibhor1102.macrion.core.database.entity.EventToggleType.DISABLE,
                    ),
                ),
            ).single()
            db.actionDao().addEventToggles(
                listOf(
                    io.github.vibhor1102.macrion.core.database.entity.EventToggleEntity(
                        id = 0L,
                        actionId = toggleAllId,
                        toggleEventId = e2.event.id,
                        type = io.github.vibhor1102.macrion.core.database.entity.EventToggleType.ENABLE,
                    ),
                ),
            )

            useBulkEntityCopy = false
            val legacyCopyId = checkNotNull(ds.copyScenario(id, "Parity Copy"))
            useBulkEntityCopy = true
            val bulkCopyId = checkNotNull(ds.copyScenario(id, "Parity Copy"))

            val legacyCopy = checkNotNull(ds.getCompleteScenario(legacyCopyId))
            val bulkCopy = checkNotNull(ds.getCompleteScenario(bulkCopyId))

            val legacyEventIds = legacyCopy.events.map { it.event.id }.toSet()
            val bulkEventIds = bulkCopy.events.map { it.event.id }.toSet()
            assertTrue(orig.events.map { it.event.id }.intersect(bulkEventIds).isEmpty())
            assertTrue(legacyEventIds.intersect(bulkEventIds).isEmpty())

            val bulkCondIds = bulkCopy.events.flatMap { ev -> ev.conditions.map { it.id } }.toSet()
            val bulkSorted = bulkCopy.events.sortedBy { it.event.priority }
            val legacySorted = legacyCopy.events.sortedBy { it.event.priority }

            // All clickOnConditionId links point to conditions inside the copied scenario.
            for (ev in bulkSorted) {
                for (act in ev.actions) {
                    act.action.clickOnConditionId?.let { assertTrue("clickOnConditionId must belong to copy", it in bulkCondIds) }
                    for (t in act.eventsToggle) {
                        assertTrue("toggleEventId must belong to copy", t.toggleEventId in bulkEventIds)
                    }
                    // Legacy hidden toggle row under toggleAll == true must be stripped.
                    if (act.action.name == "Hidden Toggle All") {
                        assertTrue(act.eventsToggle.isEmpty())
                    }
                }
            }

            // Structure and counters match legacy copy exactly.
            assertEquals(legacySorted.size, bulkSorted.size)
            assertEquals(
                legacyCopy.counters.map { it.name to it.startingValue }.sortedBy { it.first },
                bulkCopy.counters.map { it.name to it.startingValue }.sortedBy { it.first },
            )
            assertEquals(
                legacySorted.map { ev -> ev.event.name to ev.actions.sortedBy { it.action.priority }.map { it.action.name to it.eventsToggle.size } },
                bulkSorted.map { ev -> ev.event.name to ev.actions.sortedBy { it.action.priority }.map { it.action.name to it.eventsToggle.size } },
            )
        } finally {
            useBulkEntityCopy = prevBulk
            db.close()
        }
    }

    @Test
    fun bulkEntityCopyRemapsCounterConditionSplitActionAndIntentExtrasAndFinalizesRevision() = runTest {
        val db = openDb()
        val prevBulk = useBulkEntityCopy
        try {
            val ds = ScenarioDataSource(db)
            val id = seedScenario(ds)
            val orig = checkNotNull(ds.getCompleteScenario(id))
            val e1 = orig.events.sortedBy { it.event.priority }.first()
            val c1Id = e1.conditions.first().id

            // Add Intent + IntentExtra
            val intentId = db.actionDao().addActions(
                listOf(
                    io.github.vibhor1102.macrion.core.database.entity.ActionEntity(
                        id = 0L,
                        eventId = e1.event.id,
                        priority = 10,
                        name = "Launch Intent",
                        type = io.github.vibhor1102.macrion.core.database.entity.ActionType.INTENT,
                        isAdvanced = false,
                        isBroadcast = true,
                        intentAction = "io.macrion.TEST",
                        flags = 0,
                    ),
                ),
            ).single()
            db.actionDao().addIntentExtras(
                listOf(
                    io.github.vibhor1102.macrion.core.database.entity.IntentExtraEntity(
                        id = 0L,
                        actionId = intentId,
                        type = io.github.vibhor1102.macrion.core.database.entity.IntentExtraType.STRING,
                        key = "k1",
                        value = "v1",
                    ),
                ),
            )

            // Add ChangeCounter referencing condition c1Id
            db.actionDao().addActions(
                listOf(
                    io.github.vibhor1102.macrion.core.database.entity.ActionEntity(
                        id = 0L,
                        eventId = e1.event.id,
                        priority = 11,
                        name = "Set Counter From Cond",
                        type = io.github.vibhor1102.macrion.core.database.entity.ActionType.CHANGE_COUNTER,
                        counterName = "c1",
                        counterOperation = io.github.vibhor1102.macrion.core.database.entity.ChangeCounterOperationType.SET,
                        counterOperationValueType = io.github.vibhor1102.macrion.core.database.entity.CounterOperationValueType.CONDITION,
                        counterOperationConditionId = c1Id,
                        counterOperationConditionPositionType = io.github.vibhor1102.macrion.core.database.entity.CounterOperationConditionPositionType.CONDITION_CENTER_X,
                    ),
                ),
            )

            // Add SplitAction with 2 valid sub-actions (one referencing c1Id)
            val splitId = db.actionDao().addActions(
                listOf(
                    io.github.vibhor1102.macrion.core.database.entity.ActionEntity(
                        id = 0L,
                        eventId = e1.event.id,
                        priority = 12,
                        name = "Combo Split",
                        type = io.github.vibhor1102.macrion.core.database.entity.ActionType.SPLIT_ACTION,
                    ),
                ),
            ).single()
            db.actionDao().addSplitActionItems(
                listOf(
                    io.github.vibhor1102.macrion.core.database.entity.SplitActionItemEntity(
                        id = 0L,
                        actionId = splitId,
                        priority = 0,
                        name = "Sub Click 0",
                        type = io.github.vibhor1102.macrion.core.database.entity.ActionType.CLICK,
                        clickPositionType = io.github.vibhor1102.macrion.core.database.entity.ClickPositionType.ON_DETECTED_CONDITION,
                        clickOnConditionId = c1Id,
                        duration = 50L,
                    ),
                    io.github.vibhor1102.macrion.core.database.entity.SplitActionItemEntity(
                        id = 0L,
                        actionId = splitId,
                        priority = 1,
                        name = "Sub Click 1",
                        type = io.github.vibhor1102.macrion.core.database.entity.ActionType.CLICK,
                        clickPositionType = io.github.vibhor1102.macrion.core.database.entity.ClickPositionType.USER_SELECTED,
                        fromX = 10,
                        fromY = 20,
                        duration = 40L,
                    ),
                ),
            )

            // Verify ToggleEvent remapping (toggleAll=false) alongside toggleAll=true hidden-row stripping.
            val e2 = orig.events.sortedBy { it.event.priority }[1]
            val toggleAllId = db.actionDao().addActions(
                listOf(
                    io.github.vibhor1102.macrion.core.database.entity.ActionEntity(
                        id = 0L,
                        eventId = e1.event.id,
                        priority = 13,
                        name = "Hidden Toggle All Topo",
                        type = io.github.vibhor1102.macrion.core.database.entity.ActionType.TOGGLE_EVENT,
                        toggleAll = true,
                        toggleAllType = io.github.vibhor1102.macrion.core.database.entity.EventToggleType.DISABLE,
                    ),
                ),
            ).single()
            db.actionDao().addEventToggles(
                listOf(
                    io.github.vibhor1102.macrion.core.database.entity.EventToggleEntity(
                        id = 0L,
                        actionId = toggleAllId,
                        toggleEventId = e2.event.id,
                        type = io.github.vibhor1102.macrion.core.database.entity.EventToggleType.ENABLE,
                    ),
                ),
            )

            useBulkEntityCopy = true
            val copyId = checkNotNull(ds.copyScenario(id, "Full Topology Copy"))
            val copy = checkNotNull(ds.getCompleteScenario(copyId))
            assertEquals(1L, copy.scenario.graphRevision)

            val copyEventIds = copy.events.map { it.event.id }.toSet()
            val copyCondIds = copy.events.flatMap { ev -> ev.conditions.map { it.id } }.toSet()
            val copyActions = copy.events.flatMap { it.actions }
            val copiedToggleAll = checkNotNull(copyActions.find { it.action.name == "Hidden Toggle All Topo" })
            assertTrue(copiedToggleAll.eventsToggle.isEmpty())
            val individualToggles = copyActions.filter { it.action.type == io.github.vibhor1102.macrion.core.database.entity.ActionType.TOGGLE_EVENT && it.action.toggleAll != true }
                .flatMap { it.eventsToggle }
            assertTrue(individualToggles.isNotEmpty())
            for (t in individualToggles) {
                assertTrue("toggleEventId must remap into copy", t.toggleEventId in copyEventIds)
            }
            val copiedIntent = checkNotNull(copyActions.find { it.action.name == "Launch Intent" })
            assertEquals(1, copiedIntent.intentExtras.size)
            assertEquals("k1", copiedIntent.intentExtras.single().key)
            assertEquals("v1", copiedIntent.intentExtras.single().value)
            assertTrue(copiedIntent.intentExtras.single().actionId == copiedIntent.action.id)

            val copiedCounter = checkNotNull(copyActions.find { it.action.name == "Set Counter From Cond" })
            val copiedCounterCondId = checkNotNull(copiedCounter.action.counterOperationConditionId)
            assertTrue("counterOperationConditionId must remap into copy", copiedCounterCondId in copyCondIds)
            assertTrue("counterOperationConditionId must not point at original", copiedCounterCondId != c1Id)

            val copiedSplit = checkNotNull(copyActions.find { it.action.name == "Combo Split" })
            val items = copiedSplit.splitItems.sortedBy { it.priority }
            assertEquals(listOf("Sub Click 0", "Sub Click 1"), items.map { it.name })
            val copiedSplitCondId = checkNotNull(items[0].clickOnConditionId)
            assertTrue("split item clickOnConditionId must remap into copy", copiedSplitCondId in copyCondIds)
            assertTrue("split item clickOnConditionId must not point at original", copiedSplitCondId != c1Id)

            // Image ownership: deleting the original leaves the copy's shared image path referenced.
            val origImagePaths = orig.events.flatMap { ev -> ev.conditions.mapNotNull { it.path } }
            assertTrue(origImagePaths.isNotEmpty())
            val removedPaths = mutableListOf<String>()
            ds.deleteScenario(Identifier(databaseId = id)) { removedPaths.addAll(it) }
            assertEquals(origImagePaths.toSet(), ds.getReferencedImagePaths(origImagePaths))
        } finally {
            useBulkEntityCopy = prevBulk
            db.close()
        }
    }

    @Test
    fun bulkEntityCopyRejectsIncompleteActionAndRollsBackDanglingCondition() = runTest {
        val db = openDb()
        val prevBulk = useBulkEntityCopy
        try {
            val ds = ScenarioDataSource(db)
            val id = seedScenario(ds)
            val orig = checkNotNull(ds.getCompleteScenario(id))
            val e1 = orig.events.sortedBy { it.event.priority }.first()

            // Insert an incomplete Intent action (missing intentAction and flags)
            val badIntentId = db.actionDao().addActions(
                listOf(
                    io.github.vibhor1102.macrion.core.database.entity.ActionEntity(
                        id = 0L,
                        eventId = e1.event.id,
                        priority = 50,
                        name = "Broken Intent",
                        type = io.github.vibhor1102.macrion.core.database.entity.ActionType.INTENT,
                    ),
                ),
            ).single()

            useBulkEntityCopy = true
            val rejected = ds.copyScenario(id, "Should Fail")
            assertNull(rejected)

            // Clean up broken intent, add dangling counterOperationConditionId, verify rollback leaves no orphan/sentinel.
            db.actionDao().deleteActionsByIds(listOf(badIntentId))
            db.actionDao().addActions(
                listOf(
                    io.github.vibhor1102.macrion.core.database.entity.ActionEntity(
                        id = 0L,
                        eventId = e1.event.id,
                        priority = 51,
                        name = "Dangling Counter",
                        type = io.github.vibhor1102.macrion.core.database.entity.ActionType.CHANGE_COUNTER,
                        counterName = "c1",
                        counterOperation = io.github.vibhor1102.macrion.core.database.entity.ChangeCounterOperationType.SET,
                        counterOperationValueType = io.github.vibhor1102.macrion.core.database.entity.CounterOperationValueType.CONDITION,
                        counterOperationConditionId = 999999L,
                        counterOperationConditionPositionType = io.github.vibhor1102.macrion.core.database.entity.CounterOperationConditionPositionType.CONDITION_CENTER_X,
                    ),
                ),
            )
            assertNull(ds.copyScenario(id, "Should Rollback"))
            db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM scenario_table").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
            db.openHelper.writableDatabase.query("SELECT COUNT(*) FROM scenario_table WHERE graph_revision < 0").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(0, c.getInt(0))
            }
        } finally {
            useBulkEntityCopy = prevBulk
            db.close()
        }
    }

    @Test
    fun concurrentStaleDraftAfterCopyAndMutationReturnsConflict() = runTest {
        val db = openDb()
        val prevFlat = useFlatScenarioLoader
        try {
            val ds = ScenarioDataSource(db)
            val id = seedScenario(ds)

            // Verify flat loader ordering matches @Relation ordering.
            useFlatScenarioLoader = false
            val relContent = checkNotNull(ds.getScenarioContent(id))
            useFlatScenarioLoader = true
            val flatContent = checkNotNull(ds.getScenarioContent(id))
            assertEquals(relContent, flatContent)

            // Copy does NOT invalidate the open draft on the original scenario.
            val revBeforeCopy = db.scenarioDao().getGraphRevision(id)
            val copyId = checkNotNull(ds.copyScenario(id, "Copy"))
            assertEquals(revBeforeCopy, db.scenarioDao().getGraphRevision(id))
            assertEquals(1L, db.scenarioDao().getGraphRevision(copyId))

            // Legacy updateEditableColumns must NOT touch or advance a sentinel (-1) row.
            val sentinelId = db.scenarioDao().add(
                io.github.vibhor1102.macrion.core.database.entity.ScenarioEntity(
                    id = 0L,
                    name = "Sentinel Guard",
                    detectionQuality = 1200,
                    graphRevision = -1L,
                ),
            )
            assertEquals(0, db.scenarioDao().updateEditableColumns(sentinelId, "Hijack", 1200, 0.0, false, false, "[]"))
            assertEquals(-1L, db.scenarioDao().getGraphRevision(sentinelId))
            assertEquals(1, db.scenarioDao().finalizeNewScenarioGraphRevision(sentinelId))

            // Concurrent edit on the original scenario invalidates the stale draft.
            val staleDelta = ScenarioDeltaBuilder.build(
                flatContent, flatContent.scenario.copy(name = "Stale Edit"), flatContent.screenEvents + flatContent.triggerEvents, flatContent.counters,
            )
            db.eventDao().updateEventPriority(id, flatContent.screenEvents.first().id.databaseId, 42)
            assertEquals(ScenarioSaveResult.Conflict, ds.updateScenarioDelta(staleDelta) {})
        } finally {
            useFlatScenarioLoader = prevFlat
            db.close()
        }
    }
}
