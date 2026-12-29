/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import android.content.Context
import android.os.Build
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.gesture.SwipeNode
import io.github.vibhor1102.macrion.core.base.gesture.SwipePath
import io.github.vibhor1102.macrion.core.base.gesture.SwipePoint
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.ActionEntity
import io.github.vibhor1102.macrion.core.database.entity.ActionType
import io.github.vibhor1102.macrion.core.database.entity.ClickPositionType
import io.github.vibhor1102.macrion.core.database.entity.CompleteActionEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteEventEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import io.github.vibhor1102.macrion.core.database.entity.CountersEntity
import io.github.vibhor1102.macrion.core.database.entity.EventEntity
import io.github.vibhor1102.macrion.core.database.entity.EventToggleEntity
import io.github.vibhor1102.macrion.core.database.entity.EventToggleType
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.core.database.entity.IntentExtraEntity
import io.github.vibhor1102.macrion.core.database.entity.IntentExtraType
import io.github.vibhor1102.macrion.core.database.entity.ScenarioStatsEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioFolderEntity
import io.github.vibhor1102.macrion.core.domain.data.ScenarioDataSource
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.scenario.toDomain
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale
import kotlin.system.measureNanoTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class CompiledScenarioBenchmarkTest {
    @get:Rule val temporary = TemporaryFolder()

    private data class ScenarioProfile(
        val label: String,
        val eventCount: Int,
        val condsPerEvent: Int,
        val actionsPerEvent: Int,
        val uniqueAssets: Int,
        val counterCount: Int,
    )

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun buildSyntheticScenario(scenarioId: Long, profile: ScenarioProfile): CompleteScenario {
        var nextCondId = scenarioId * 100_000L + 1L
        var nextActId = scenarioId * 100_000L + 1L
        var nextExtraId = scenarioId * 100_000L + 1L
        var nextToggleId = scenarioId * 100_000L + 1L
        val curve = SwipePath(
            listOf(
                SwipeNode(SwipePoint(100f, 200f), null, SwipePoint(150f, 260f)),
                SwipeNode(SwipePoint(400f, 500f), SwipePoint(350f, 440f), null),
            )
        )
        val events = ArrayList<CompleteEventEntity>(profile.eventCount)
        val firstEventId = scenarioId * 10_000L + 1L
        for (e in 0 until profile.eventCount) {
            val evId = firstEventId + e
            val isScreen = e % 6 != 5
            val conditions = ArrayList<ConditionEntity>(profile.condsPerEvent)
            for (c in 0 until profile.condsPerEvent) {
                val cId = nextCondId++
                val assetPath = "assets/template_${(e * 3 + c) % profile.uniqueAssets}.png"
                conditions.add(
                    if (isScreen) {
                        ConditionEntity(
                            id = cId,
                            eventId = evId,
                            name = "Cond $e-$c",
                            type = ConditionType.ON_IMAGE_DETECTED,
                            priority = c,
                            shouldBeDetected = true,
                            path = assetPath,
                            areaLeft = 10 + c,
                            areaTop = 20 + c,
                            areaRight = 110 + c,
                            areaBottom = 90 + c,
                            threshold = 5,
                            detectionType = 1,
                            detectionAreaLeft = 0,
                            detectionAreaTop = 0,
                            detectionAreaRight = 1080,
                            detectionAreaBottom = 2400,
                        )
                    } else {
                        ConditionEntity(
                            id = cId,
                            eventId = evId,
                            name = "Trig $e-$c",
                            type = ConditionType.ON_TIMER_REACHED,
                            priority = 0,
                            timerValueMs = 1000L + c * 500L,
                            restartWhenReached = true,
                        )
                    }
                )
            }
            val actions = ArrayList<CompleteActionEntity>(profile.actionsPerEvent)
            for (a in 0 until profile.actionsPerEvent) {
                val aId = nextActId++
                when (a % 4) {
                    0 -> actions.add(
                        CompleteActionEntity(
                            ActionEntity(
                                id = aId, eventId = evId, priority = a, name = "Click $e-$a",
                                type = ActionType.CLICK,
                                clickPositionType = if (isScreen) ClickPositionType.ON_DETECTED_CONDITION else ClickPositionType.USER_SELECTED,
                                x = if (isScreen) null else 500,
                                y = if (isScreen) null else 800,
                                clickOnConditionId = if (isScreen) conditions[a % conditions.size].id else null,
                                pressDuration = 50L,
                            )
                        )
                    )
                    1 -> actions.add(
                        CompleteActionEntity(
                            ActionEntity(
                                id = aId, eventId = evId, priority = a, name = "Swipe $e-$a",
                                type = ActionType.SWIPE,
                                fromX = 100, fromY = 200, toX = 400, toY = 500,
                                swipeDuration = 250L, swipePath = curve,
                            )
                        )
                    )
                    2 -> actions.add(
                        CompleteActionEntity(
                            ActionEntity(
                                id = aId, eventId = evId, priority = a, name = "Toggle $e-$a",
                                type = ActionType.TOGGLE_EVENT,
                                toggleAll = false,
                                toggleAllType = EventToggleType.TOGGLE,
                            ),
                            eventsToggle = listOf(
                                EventToggleEntity(
                                    id = nextToggleId++,
                                    actionId = aId,
                                    type = EventToggleType.ENABLE,
                                    toggleEventId = firstEventId + ((e + 1) % profile.eventCount),
                                )
                            ),
                        )
                    )
                    else -> actions.add(
                        CompleteActionEntity(
                            ActionEntity(
                                id = aId, eventId = evId, priority = a, name = "Intent $e-$a",
                                type = ActionType.INTENT,
                                isAdvanced = false, isBroadcast = true,
                                intentAction = "io.github.vibhor1102.macrion.ACTION_$a",
                                flags = 0,
                            ),
                            intentExtras = listOf(
                                IntentExtraEntity(nextExtraId++, aId, IntentExtraType.STRING, "k", "v_$e")
                            ),
                        )
                    )
                }
            }
            events.add(
                CompleteEventEntity(
                    event = EventEntity(
                        id = evId,
                        scenarioId = scenarioId,
                        name = "Event $e",
                        conditionOperator = 1,
                        priority = if (isScreen) e else -1,
                        enabledOnStart = true,
                        type = if (isScreen) EventType.IMAGE_EVENT else EventType.TRIGGER_EVENT,
                        keepDetecting = if (isScreen) false else null,
                        detectionCooldownMs = if (isScreen) 100L else null,
                        folderName = "Folder_${e % 5}",
                    ),
                    actions = actions,
                    conditions = conditions,
                )
            )
        }
        val counters = List(profile.counterCount) { i ->
            CountersEntity("counter_$i", scenarioId, i * 1.5)
        }
        val folders = List(5) { i -> ScenarioFolderEntity("Folder_$i", i * (profile.eventCount / 5)) }
        return CompleteScenario(
            scenario = ScenarioEntity(
                id = scenarioId,
                name = "${profile.label} Scenario",
                detectionQuality = 700,
                folders = folders,
            ),
            events = events,
            counters = counters,
        )
    }

    @Test
    fun sameDistinctActionEditsThroughRoomSaveTargetedRoomUpdateAndCsgJournal() = runTest {
        val profile = ScenarioProfile("Large", eventCount = 120, condsPerEvent = 3, actionsPerEvent = 4, uniqueAssets = 24, counterCount = 20)
        val original = buildSyntheticScenario(1L, profile)
        val usage = ScenarioStatsEntity(0, 1, 1700000000000L, 17)
        val target = original.events.first().actions.first().action
        val root = temporary.newFolder()
        fun openRoom(name: String) = Room.databaseBuilder(context(), ClickDatabase::class.java, File(root, name).absolutePath)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .allowMainThreadQueries()
            .build()
        fun openStore() = CompiledScenarioStore(context(), File(root, "csg.db").absolutePath, compactionDeltaThreshold = 12)
        val seed = openRoom("whole.db").useRoom { room ->
            configureFullSync(room)
            ClickDatabaseBridge.insertIntoRoom(room, original, usage, assignNewScenarioId = false)
            val source = ScenarioDataSource(room)
            val (scenario, events, counters) = source.getCompleteScenario(1)!!.toDomain()
            assertTrue(source.updateScenario(scenario, events, counters) {})
            source.getCompleteScenario(1)!!.canonicalRoomOrder()
        }
        openRoom("targeted.db").useRoom { room ->
            configureFullSync(room)
            ClickDatabaseBridge.insertIntoRoom(room, seed, usage, assignNewScenarioId = false)
            installRevisionTriggers(room)
        }
        openStore().use { it.putSnapshot(ClickDatabaseBridge.compileFromCompleteScenario(seed, usage)) }

        fun expected(name: String) = seed.copy(events = seed.events.map { event ->
            if (event.event.id != target.eventId) event else event.copy(actions = event.actions.map {
                if (it.action.id != target.id) it else it.copy(action = it.action.copy(name = name))
            })
        })
        suspend fun verifyRoom(room: ClickDatabase, desired: CompleteScenario) {
            val state = room.withTransaction { room.readRoomScenario(1)!! }
            assertEquals(desired, state.complete.canonicalRoomOrder())
            assertEquals(usage, state.stats!!.copy(id = 0))
        }
        fun verifyStore(store: CompiledScenarioStore, desired: CompleteScenario) {
            val snapshot = store.loadSnapshot(1)!!
            assertEquals(desired, ClickDatabaseBridge.materializeCompleteScenario(snapshot).canonicalRoomOrder())
            assertEquals(usage, snapshot.roomUsage())
        }

        val (scenario, events, counters) = seed.toDomain()
        suspend fun whole(room: ClickDatabase, name: String) {
            val edited = events.map { event ->
                if (event.id.databaseId != target.eventId) event else event.copyEvent(event.actions.map { action ->
                    if (action.id.databaseId == target.id) (action as Click).copy(name = name) else action
                })
            }
            assertTrue(ScenarioDataSource(room).updateScenario(scenario, edited, counters) {})
        }
        suspend fun targeted(room: ClickDatabase, name: String, revision: Long) = room.withTransaction {
            room.openHelper.writableDatabase.compileStatement(
                "UPDATE action_table SET name=? WHERE id=? AND eventId=? AND (SELECT revision FROM edit_head)=?",
            ).use {
                it.bindString(1, name)
                it.bindLong(2, target.id)
                it.bindLong(3, target.eventId)
                it.bindLong(4, revision)
                it.executeUpdateDelete()
            }
        }
        var revision = openStore().use { it.openLazy(1)!!.revision }
        fun editor(store: CompiledScenarioStore) = EditorGraphSession(1, store, store.openLazy(1)!!) {}
        fun compiled(session: EditorGraphSession, name: String): Boolean {
            assertEquals(revision, session.revision)
            session.stage(ScenarioDelta.UpdateActionName(target.id, name))
            val result = checkNotNull(session.commit())
            assertTrue(result.changed)
            revision = result.revision
            return result.compacted
        }

        // Warm sessions retain their original draft and expected revisions. Reopen measurements
        // retain the exact same draft but recreate each database and writer for every save.
        var ordinal = 0
        for (reopen in listOf(false, true)) {
            val samples = List(3) { mutableListOf<Long>() }
            var compactions = 0
            val count = if (reopen) 12 else 36
            val warmup = if (reopen) 0 else 4
            val wholeDb = if (reopen) null else openRoom("whole.db").also { configureFullSync(it) }
            val targetDb = if (reopen) null else openRoom("targeted.db").also { configureFullSync(it) }
            val store = if (reopen) null else openStore().also { assertEquals(2, it.writerSynchronousModeForTest()) }
            val session = store?.let(::editor)
            try {
                repeat(count + warmup) { index ->
                    val name = "Tap revision $ordinal"
                    val desired = expected(name)
                    val expectedRevision = ordinal.toLong()
                    for (step in 0..2) {
                        val path = (step + index) % 3
                        var compacted = false
                        val ns = measureNanoTime {
                            when (path) {
                                0 -> if (wholeDb != null) whole(wholeDb, name)
                                    else openRoom("whole.db").useRoom { configureFullSync(it); whole(it, name) }
                                1 -> if (targetDb != null) assertEquals(1, targeted(targetDb, name, expectedRevision))
                                    else openRoom("targeted.db").useRoom {
                                        configureFullSync(it)
                                        assertEquals(1, targeted(it, name, expectedRevision))
                                    }
                                2 -> compacted = if (session != null) compiled(session, name)
                                    else openStore().use {
                                        assertEquals(2, it.writerSynchronousModeForTest())
                                        compiled(editor(it), name)
                                    }
                            }
                        }
                        if (index >= warmup) {
                            samples[path].add(ns)
                            if (compacted) compactions++
                        }
                    }
                    // Deliberately outside timing. Verify all entities, child identities and nonzero usage on every save.
                    if (wholeDb != null) verifyRoom(wholeDb, desired) else openRoom("whole.db").useRoom { verifyRoom(it, desired) }
                    if (targetDb != null) verifyRoom(targetDb, desired) else openRoom("targeted.db").useRoom { verifyRoom(it, desired) }
                    if (store != null) verifyStore(store, desired) else openStore().use { verifyStore(it, desired) }
                    ordinal++
                    assertEquals(ordinal.toLong(), revision.number)
                }
            } finally {
                wholeDb?.close()
                targetDb?.close()
                store?.close()
            }
            assertEquals(count / 12, compactions)
            val label = if (reopen) "reopen" else "warm"
            println("$label $count saves, 120 events, WAL/FULL, $compactions measured compactions. " +
                listOf("Room editor", "Room revision", "CSG").zip(samples).joinToString { (path, times) ->
                    "%s %.2f ms (median %.2f, p95 %.2f)".format(Locale.ROOT, path, times.sum() / 1e6,
                        times.sorted()[times.size / 2] / 1e6, times.sorted()[(times.size * 95 - 1) / 100] / 1e6)
                })
        }
        openRoom("targeted.db").useRoom { room ->
            room.scenarioDao().incrementScenarioStats(1, usage.lastStartTimestampMs + 1)
            assertEquals(0, targeted(room, "Stale", ordinal.toLong()))
        }
    }

    // Benchmark-only single-scenario database. Any writer, including a legacy DAO or FK cascade,
    // advances the revision. A product implementation needs per-scenario ownership and migration.
    private suspend fun installRevisionTriggers(room: ClickDatabase) = room.withTransaction {
        val db = room.openHelper.writableDatabase
        db.execSQL("CREATE TABLE edit_head (revision INTEGER NOT NULL)")
        db.execSQL("INSERT INTO edit_head VALUES (0)")
        for (table in listOf("scenario", "scenario_usage", "event", "condition", "action",
            "intent_extra", "event_toggle", "split_action_item", "counters")) {
            for (operation in listOf("INSERT", "UPDATE", "DELETE")) {
                db.execSQL("CREATE TRIGGER edit_${table}_$operation AFTER $operation ON ${table}_table " +
                    "BEGIN UPDATE edit_head SET revision = revision + 1; END")
            }
        }
    }

    private suspend fun configureFullSync(room: ClickDatabase) {
        room.openHelper.writableDatabase.execSQL("PRAGMA synchronous=FULL")
        room.withTransaction {
            val db = room.openHelper.writableDatabase
            db.query("PRAGMA journal_mode").use {
                check(it.moveToFirst())
                assertEquals("wal", it.getString(0).lowercase())
            }
            db.query("PRAGMA synchronous").use {
                check(it.moveToFirst())
                assertEquals(2, it.getInt(0))
            }
        }
    }

    private fun io.github.vibhor1102.macrion.core.domain.model.event.Event.copyEvent(
        newActions: List<io.github.vibhor1102.macrion.core.domain.model.action.Action>
    ): io.github.vibhor1102.macrion.core.domain.model.event.Event = when (this) {
        is io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent -> this.copy(actions = newActions)
        is io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent -> this.copy(actions = newActions)
    }
}
