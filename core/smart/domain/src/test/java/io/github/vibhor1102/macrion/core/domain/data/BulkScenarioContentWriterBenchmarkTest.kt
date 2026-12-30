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

import android.os.Build
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import android.graphics.Point
import android.graphics.Rect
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
class BulkScenarioContentWriterBenchmarkTest {

    @Test
    fun bulkScenarioWriter_countsExactSqlStatementsOn50Event200Cond200ActionScenario() = runTest {
        val sqlCount = AtomicInteger(0)
        val selectCount = AtomicInteger(0)
        val writeCount = AtomicInteger(0)
        val directExecutor = Executor { it.run() }

        val database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            ClickDatabase::class.java,
        )
            .allowMainThreadQueries()
            .setQueryCallback(
                RoomDatabase.QueryCallback { sqlQuery, _ ->
                    val normalized = sqlQuery.trimStart().uppercase()
                    if (normalized.startsWith("BEGIN") || normalized.startsWith("COMMIT") ||
                        normalized.startsWith("END") || normalized.startsWith("PRAGMA") ||
                        normalized.startsWith("SAVEPOINT") || normalized.startsWith("RELEASE") ||
                        normalized.contains("ROOM_TABLE_MODIFICATION_LOG") ||
                        normalized.contains("LAST_INSERT_ROWID")
                    ) {
                        return@QueryCallback
                    }
                    sqlCount.incrementAndGet()
                    if (normalized.startsWith("SELECT")) selectCount.incrementAndGet()
                    else writeCount.incrementAndGet()
                },
                directExecutor,
            )
            .build()

        try {
            val dataSource = ScenarioDataSource(database)
            val scenario = Scenario(Identifier(tempId = 1L), "Large Scenario", 600)
            var nextTemp = 10L
            fun tempId() = Identifier(tempId = nextTemp++)

            val events = (0 until 50).map { evIdx ->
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
                val actions = (0 until 4).map { aIdx ->
                    Click(
                        id = tempId(),
                        eventId = evId,
                        name = "Click_${evIdx}_$aIdx",
                        priority = aIdx,
                        pressDuration = 50L,
                        positionType = Click.PositionType.USER_SELECTED,
                        position = Point(50 + aIdx, 50 + evIdx),
                        clickOnConditionId = null,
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
                Counter(
                    counterName = "counter_$idx",
                    defaultValue = idx.toDouble(),
                    scenarioId = scenario.id,
                )
            }

            // 1. Brand-new scenario import/insert (previous writer: ~140+ statements incl. 100+ redundant SELECTs & 10 counter upserts)
            sqlCount.set(0); selectCount.set(0); writeCount.set(0)
            val t0 = System.nanoTime()
            val scenarioDbId = requireNotNull(dataSource.addCompleteScenario(scenario, events, counters))
            val insertMs = (System.nanoTime() - t0) / 1_000_000L
            val insertSql = sqlCount.get(); val insertSel = selectCount.get(); val insertWr = writeCount.get()

            // Load persisted domain graph back for Save benchmarks.
            val loaded = dataSource.getScenarioContent(scenarioDbId)!!
            val loadedScenario = loaded.scenario
            val loadedEvents = loaded.screenEvents
            val loadedCounters = loaded.counters

            // 2. No-op Save (previous writer: ~250+ statements incl. 100 SELECTs + unconditional UPDATE on every event/cond/action + 10 counter upserts)
            sqlCount.set(0); selectCount.set(0); writeCount.set(0)
            val t1 = System.nanoTime()
            dataSource.updateScenario(loadedScenario, loadedEvents, loadedCounters) {}
            val noopMs = (System.nanoTime() - t1) / 1_000_000L
            val noopSql = sqlCount.get(); val noopSel = selectCount.get(); val noopWr = writeCount.get()

            // 3. Single-condition edit Save
            val firstEvent = loadedEvents.first()
            val editedCond = (firstEvent.conditions.first() as ScreenCondition.Color).copy(name = "EditedName")
            val editedEvents = listOf(firstEvent.copy(conditions = listOf(editedCond) + firstEvent.conditions.drop(1))) +
                loadedEvents.drop(1)
            sqlCount.set(0); selectCount.set(0); writeCount.set(0)
            val t2 = System.nanoTime()
            dataSource.updateScenario(loadedScenario, editedEvents, loadedCounters) {}
            val editMs = (System.nanoTime() - t2) / 1_000_000L
            val editSql = sqlCount.get(); val editSel = selectCount.get(); val editWr = writeCount.get()

            println(
                "BULK_WRITER_BENCH (50e/200c/200a/10ctr): " +
                    "insert=${insertSql}sql (${insertSel}sel,${insertWr}wr) ${insertMs}ms | " +
                    "noopSave=${noopSql}sql (${noopSel}sel,${noopWr}wr) ${noopMs}ms | " +
                    "singleEdit=${editSql}sql (${editSel}sel,${editWr}wr) ${editMs}ms"
            )

            // Verify bulk graph writer slashes query round-trips:
            // Previously ~250+ statements on no-op Save (50+50 SELECTs + unconditional UPDATE on every row + 10 counter upserts).
            assertTrue("No-op save should use <= 8 SELECTs, got $noopSel", noopSel <= 8)
            assertTrue("No-op save should write <= 8 statements, got $noopWr", noopWr <= 8)
            assertTrue("Single-condition edit should write <= 10 statements, got $editWr", editWr <= 10)
            assertTrue("No-op save should stay <= 20 total SQL statements, got $noopSql", noopSql <= 20)
        } finally {
            database.close()
        }
    }
}
