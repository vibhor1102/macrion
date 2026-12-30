/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.domain.data

import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.intent.IntentExtra
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.EventToggle
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class BulkScenarioSqliteInserterBenchmarkTest {

    private fun buildFixture(eventCount: Int): Triple<Scenario, List<ScreenEvent>, List<Counter>> {
        val scenario = Scenario(Identifier(tempId = 1L), "Bulk Fixture $eventCount", 600)
        var nextTemp = 10L
        fun tempId() = Identifier(tempId = nextTemp++)

        val events = (0 until eventCount).map { evIdx ->
            val evId = tempId()
            val conditions = (0 until 4).map { cIdx ->
                ScreenCondition.Color(
                    id = tempId(),
                    eventId = evId,
                    name = "Cond_${evIdx}_$cIdx",
                    color = -0x10000,
                    threshold = 5,
                    detectionArea = Rect(0, 0, 100, 100),
                    shouldBeDetected = true,
                    priority = cIdx,
                )
            }
            val actions = (0 until 4).mapIndexed { aIdx, _ ->
                Click(
                    id = tempId(),
                    eventId = evId,
                    name = "Click_${evIdx}_$aIdx",
                    priority = aIdx,
                    pressDuration = 50L,
                    positionType = if (aIdx == 0) Click.PositionType.ON_DETECTED_CONDITION else Click.PositionType.USER_SELECTED,
                    position = if (aIdx == 0) null else Point(50 + aIdx, 50 + evIdx),
                    clickOnConditionId = if (aIdx == 0) conditions.first().id else null,
                    clickOffset = null,
                )
            }
            ScreenEvent(
                id = evId,
                scenarioId = scenario.id,
                name = "Event_$evIdx",
                conditionOperator = AND,
                priority = evIdx,
                conditions = conditions,
                actions = actions,
                enabledOnStart = true,
                keepDetecting = false,
                cooldownMs = 0L,
            )
        }
        val counters = (0 until 10).map { idx ->
            Counter(counterName = "counter_$idx", defaultValue = idx.toDouble(), scenarioId = scenario.id)
        }
        return Triple(scenario, events, counters)
    }

    private fun newDb(sqlCount: AtomicInteger): ClickDatabase = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        ClickDatabase::class.java,
    )
        .allowMainThreadQueries()
        .setQueryCallback(
            RoomDatabase.QueryCallback { sqlQuery, _ ->
                val norm = sqlQuery.trimStart().uppercase()
                if (!norm.startsWith("BEGIN") && !norm.startsWith("COMMIT") &&
                    !norm.startsWith("END") && !norm.startsWith("PRAGMA") &&
                    !norm.startsWith("SAVEPOINT") && !norm.startsWith("RELEASE") &&
                    !norm.contains("ROOM_TABLE_MODIFICATION_LOG") &&
                    !norm.contains("LAST_INSERT_ROWID")
                ) {
                    sqlCount.incrementAndGet()
                }
            },
            Executor { it.run() },
        )
        .build()

    @Test
    fun multiRowBulkInsert_beatsRoomByOver10xInSqlAndMatchesGraphAndRollsBack() = runTest {
        val sqlRoom = AtomicInteger(0)
        val sqlBulk = AtomicInteger(0)
        val dbRoom = newDb(sqlRoom)
        val dbBulk = newDb(sqlBulk)
        try {
            val dsRoom = ScenarioDataSource(dbRoom)
            val (scenario, events, counters) = buildFixture(eventCount = 50)

            // 1. Room baseline (50e / 200c / 200a / 10ctr)
            sqlRoom.set(0)
            val t0 = System.nanoTime()
            val roomId = requireNotNull(dsRoom.addCompleteScenario(scenario, events, counters))
            val roomMs = (System.nanoTime() - t0) / 1_000_000L

            // 2. Multi-row RETURNING bulk insert
            sqlBulk.set(0)
            val t1 = System.nanoTime()
            val bulkId = BulkScenarioSqliteInserter.insertCompleteScenario(dbBulk, scenario, events, counters)
            val bulkMs = (System.nanoTime() - t1) / 1_000_000L

            val sqlRatio = sqlRoom.get().toDouble() / sqlBulk.get().coerceAtLeast(1)
            val timeRatio = roomMs.toDouble() / bulkMs.coerceAtLeast(1L)
            println(
                "MULTIROW_INSERT_BENCH (50e/200c/200a/10ctr): " +
                    "room=${sqlRoom.get()}sql ${roomMs}ms | " +
                    "bulk=${sqlBulk.get()}sql ${bulkMs}ms | " +
                    "sqlReduction=${"%.2f".format(sqlRatio)}x | timeSpeedup=${"%.2f".format(timeRatio)}x"
            )

            // Verify exact round-trip graph parity including clickOnConditionId FK mapping!
            val roomGraph = dsRoom.getScenarioContent(roomId)!!
            val bulkGraph = ScenarioDataSource(dbBulk).getScenarioContent(bulkId)!!
            assertEquals(roomGraph.screenEvents.size, bulkGraph.screenEvents.size)
            assertEquals(roomGraph.counters.size, bulkGraph.counters.size)
            roomGraph.screenEvents.zip(bulkGraph.screenEvents).forEach { (rEv, bEv) ->
                assertEquals(rEv.name, bEv.name)
                assertEquals(rEv.conditions.size, bEv.conditions.size)
                assertEquals(rEv.actions.size, bEv.actions.size)
                val bClick = bEv.actions.first() as Click
                assertEquals(bEv.conditions.first().id, bClick.clickOnConditionId)
            }

            // Verify atomic rollback on error before commit
            var threw = false
            try {
                BulkScenarioSqliteInserter.insertCompleteScenario(
                    dbBulk, scenario.copy(name = "Should Rollback"), events, counters,
                    beforeCommit = { error("boom") },
                )
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue(threw)
            assertEquals(1, dbBulk.openHelper.readableDatabase.query("SELECT COUNT(*) FROM scenario_table").use {
                it.moveToFirst(); it.getInt(0)
            })
            assertTrue("Expected >10x SQL reduction, got $sqlRatio", sqlRatio > 10.0)
        } finally {
            dbRoom.close()
            dbBulk.close()
        }
    }

    @Test
    fun bulkInsert_handlesPreExistingRowsAutoincrementGapsAndAllDependentRefs() = runTest {
        val db = newDb(AtomicInteger(0))
        try {
            val dataSource = ScenarioDataSource(db).apply {
                experimentalBulkInsertEnabled = true
            }
            // Seed pre-existing scenario and create AUTOINCREMENT gaps by deleting it.
            val (seedScenario, seedEvents, seedCounters) = buildFixture(eventCount = 5)
            val seedId = requireNotNull(dataSource.addCompleteScenario(seedScenario, seedEvents, seedCounters))
            dataSource.deleteScenario(Identifier(databaseId = seedId)) {}

            // Now insert a complex scenario with EventToggle, IntentExtra, and ChangeCounter referencing ConditionPosition.
            val scenario = Scenario(Identifier(tempId = 100L), "Gap & Ref Scenario", 600)
            val evA = Identifier(tempId = 101L)
            val evB = Identifier(tempId = 102L)
            val condA = ScreenCondition.Color(
                id = Identifier(tempId = 103L), eventId = evA, name = "CondA",
                color = -0xff0100, threshold = 5, detectionArea = Rect(0, 0, 50, 50),
                shouldBeDetected = true, priority = 0,
            )
            val condB = ScreenCondition.Color(
                id = Identifier(tempId = 104L), eventId = evB, name = "CondB",
                color = -0xffff01, threshold = 5, detectionArea = Rect(0, 0, 50, 50),
                shouldBeDetected = true, priority = 0,
            )
            val toggleAction = ToggleEvent(
                id = Identifier(tempId = 105L), eventId = evA, name = "ToggleB", priority = 0,
                toggleAll = false, toggleAllType = null,
                eventToggles = listOf(
                    EventToggle(
                        id = Identifier(tempId = 106L), actionId = Identifier(tempId = 105L),
                        targetEventId = evB, toggleType = ToggleEvent.ToggleType.ENABLE,
                    )
                ),
            )
            val intentAction = Intent(
                id = Identifier(tempId = 107L), eventId = evA, name = "SendIntent", priority = 1,
                isAdvanced = true, isBroadcast = true, intentAction = "io.test.ACTION",
                componentName = null, flags = 0,
                extras = listOf(
                    IntentExtra(
                        id = Identifier(tempId = 108L), actionId = Identifier(tempId = 107L),
                        key = "k1", value = "v1",
                    )
                ),
            )
            val counterAction = ChangeCounter(
                id = Identifier(tempId = 109L), eventId = evB, name = "ReadPos", priority = 0,
                counterName = "pos", operation = ChangeCounter.OperationType.SET,
                operationValue = CounterOperationValue.ConditionPosition(
                    conditionId = condB.id,
                    coordinate = io.github.vibhor1102.macrion.core.domain.model.counter.ConditionCoordinate.CENTER_X,
                ),
            )
            val events = listOf(
                ScreenEvent(
                    id = evA, scenarioId = scenario.id, name = "EvA", conditionOperator = AND,
                    priority = 0, conditions = listOf(condA), actions = listOf(toggleAction, intentAction),
                    enabledOnStart = true, keepDetecting = false, cooldownMs = 0L,
                ),
                ScreenEvent(
                    id = evB, scenarioId = scenario.id, name = "EvB", conditionOperator = AND,
                    priority = 1, conditions = listOf(condB), actions = listOf(counterAction),
                    enabledOnStart = true, keepDetecting = false, cooldownMs = 0L,
                ),
            )
            val counters = listOf(Counter(counterName = "pos", defaultValue = 0.0, scenarioId = scenario.id))

            val insertedId = requireNotNull(dataSource.addCompleteScenario(scenario, events, counters))
            val loaded = requireNotNull(dataSource.getScenarioContent(insertedId))

            assertEquals(2, loaded.screenEvents.size)
            val loadedEvA = loaded.screenEvents[0]
            val loadedEvB = loaded.screenEvents[1]
            val loadedToggle = loadedEvA.actions[0] as ToggleEvent
            assertEquals(loadedEvB.id, loadedToggle.eventToggles.single().targetEventId)
            val loadedIntent = loadedEvA.actions[1] as Intent
            assertEquals("k1", loadedIntent.extras?.single()?.key)
            assertEquals("v1", loadedIntent.extras?.single()?.value)
            val loadedCounter = loadedEvB.actions[0] as ChangeCounter
            val posVal = loadedCounter.operationValue as CounterOperationValue.ConditionPosition
            assertEquals(loadedEvB.conditions.single().id, posVal.conditionId)
        } finally {
            db.close()
        }
    }

    @Test
    fun schemaDriftGuard_everyHandwrittenColumnListMatchesPragmaTableInfo() = runTest {
        val db = newDb(AtomicInteger(0))
        try {
            val sqlite = db.openHelper.readableDatabase
            val expectedByTable = listOf(
                Triple("event_table", BulkScenarioSqliteInserter.EVENT_COLUMNS, true),
                Triple("condition_table", BulkScenarioSqliteInserter.CONDITION_COLUMNS, true),
                Triple("action_table", BulkScenarioSqliteInserter.ACTION_COLUMNS, true),
                Triple("counters_table", BulkScenarioSqliteInserter.COUNTER_COLUMNS, false),
            )
            for ((table, handwritten, hasAutoId) in expectedByTable) {
                val actualCols = mutableSetOf<String>()
                sqlite.query("PRAGMA table_info(`$table`)").use { cursor ->
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(1)
                        if (hasAutoId && name == "id") continue
                        actualCols += name
                    }
                }
                assertEquals(
                    "Schema drift detected on $table! Update BulkScenarioSqliteInserter column list.",
                    actualCols,
                    handwritten.toSet(),
                )
                assertEquals("Duplicate column in handwritten list for $table", handwritten.size, handwritten.toSet().size)
            }
        } finally {
            db.close()
        }
    }
}
