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
        val snapshot = ClickDatabaseBridge.compileFromCompleteScenario(original)
        val targetEventId = original.events.first().event.id
        val target = original.events.first().actions.first().action
        val root = temporary.newFolder()
        fun openRoomDatabase(name: String): ClickDatabase = Room.databaseBuilder(context(), ClickDatabase::class.java, File(root, name).absolutePath)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .allowMainThreadQueries()
            .build()

        openRoomDatabase("whole.db").useRoom { wholeRoom ->
            openRoomDatabase("targeted.db").useRoom { targetedRoom ->
                CompiledScenarioStore(context(), File(root, "csg.db").absolutePath, compactionDeltaThreshold = 12).use { csg ->
                    configureFullSync(wholeRoom)
                    configureFullSync(targetedRoom)
                    assertEquals(2, csg.writerSynchronousModeForTest())
                    ClickDatabaseBridge.exportToClickDatabase(wholeRoom, snapshot)
                    val wholePath = ScenarioDataSource(wholeRoom)
                    // Normalize the synthetic seed once through the real editor writer before
                    // seeding the other paths. The timed changes must affect only the target name.
                    val (initialScenario, initialEvents, initialCounters) = wholePath.getCompleteScenario(1L)!!.toDomain()
                    assertTrue(wholePath.updateScenario(initialScenario, initialEvents, initialCounters) {})
                    val persistedSeed = wholePath.getCompleteScenario(1L)!!
                    ClickDatabaseBridge.insertIntoRoom(targetedRoom, persistedSeed, assignNewScenarioId = false)
                    csg.putSnapshot(ClickDatabaseBridge.compileFromCompleteScenario(persistedSeed))
                    val (scenario, events, counters) = wholePath.getCompleteScenario(1L)!!.toDomain()
                    val editor = EditorGraphSession(1, csg, csg.openLazy(1)!!) {}
                    val names = List(40) { "Tap revision " + it }
                    val whole = ArrayList<Long>()
                    val targeted = ArrayList<Long>()
                    val compiled = ArrayList<Long>()
                    var previousName = target.name

                    suspend fun saveWhole(name: String) {
                        val edited = events.map { event ->
                            if (event.id.databaseId != targetEventId) event else {
                                val actions = event.actions.map { action ->
                                    if (action.id.databaseId == target.id) (action as Click).copy(name = name) else action
                                }
                                event.copyEvent(actions)
                            }
                        }
                        assertTrue(wholePath.updateScenario(scenario, edited, counters) {})
                    }

                    suspend fun saveTargeted(name: String) = targetedRoom.withTransaction {
                        targetedRoom.openHelper.writableDatabase.compileStatement(
                            "UPDATE action_table SET name = ? WHERE id = ? AND eventId = ? AND name = ?",
                        ).use { statement ->
                            statement.bindString(1, name)
                            statement.bindLong(2, target.id)
                            statement.bindLong(3, targetEventId)
                            statement.bindString(4, previousName)
                            assertEquals(1, statement.executeUpdateDelete())
                        }
                    }

                    fun saveCompiled(name: String) {
                        editor.stage(ScenarioDelta.UpdateActionName(target.id, name))
                        checkNotNull(editor.commit())
                    }

                    for ((index, name) in names.withIndex()) {
                        // Rotate order so no backend always benefits from running first or last.
                        val tasks: List<Pair<MutableList<Long>, suspend () -> Unit>> = listOf(
                            whole to { saveWhole(name) },
                            targeted to { saveTargeted(name) },
                            compiled to { saveCompiled(name) },
                        )
                        for (step in tasks.indices) {
                            val (samples, save) = tasks[(step + index) % tasks.size]
                            val ns = measureNanoTime { save() }
                            if (index >= 4) samples.add(ns)
                        }
                        previousName = name
                    }

                    val wholeResult = wholeRoom.withTransaction { wholeRoom.readRoomScenario(1L)!! }
                    val targetedResult = targetedRoom.withTransaction { targetedRoom.readRoomScenario(1L)!! }
                    val csgResult = RoomScenarioState(ClickDatabaseBridge.materializeCompleteScenario(csg.loadSnapshot(1L)!!), null)
                    assertEquals(wholeResult.fingerprint(), targetedResult.fingerprint())
                    assertEquals(wholeResult.fingerprint(), csgResult.fingerprint())
                    assertEquals(names.last(), wholeResult.complete.events.first().actions.first().action.name)
                    assertEquals(names.last(), editor.event(0).actions.first().action.name)
                    assertEquals(40L, editor.revision.number)
                    assertEquals(3L, csg.metrics().compactions)

                    val fullMs = whole.sum() / 1e6
                    val targetedMs = targeted.sum() / 1e6
                    val csgMs = compiled.sum() / 1e6
                    println(
                        "36 matched saves after warm-up, 120 events, WAL/FULL, 3 CSG compactions: " +
                            "Room editor %.2f ms, Room targeted %.2f ms, CSG %.2f ms, CSG vs editor %.2fx, CSG vs targeted %.2fx"
                                .format(Locale.ROOT, fullMs, targetedMs, csgMs, fullMs / csgMs, targetedMs / csgMs),
                    )
                }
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
