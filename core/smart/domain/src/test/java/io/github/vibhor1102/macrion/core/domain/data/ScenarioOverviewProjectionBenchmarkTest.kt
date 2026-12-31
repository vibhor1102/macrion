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
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.toDomain
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ScenarioOverviewProjectionBenchmarkTest {

    @Test
    fun sqlOverviewProjection_matchesRelationBaselineAndReducesHydratedRows() = runTest {
        val database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            ClickDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()

        try {
            val dataSource = ScenarioDataSource(database)
            // 10 scenarios (including 1 empty scenario) x 20 events x 8 conditions x 6 actions
            // = 180 events, 1,440 conditions, 1,080 actions.
            var nextTemp = 1L
            fun tempId() = Identifier(tempId = nextTemp++)

            for (sIdx in 0 until 10) {
                val scenario = Scenario(tempId(), "Scenario_${sIdx.toString().padStart(2, '0')}", 600)
                val events = if (sIdx == 0) emptyList() else (0 until 20).map { evIdx ->
                    val evId = tempId()
                    val conds = (0 until 8).map { cIdx ->
                        ScreenCondition.Color(
                            id = tempId(), eventId = evId, name = "C_${sIdx}_${evIdx}_$cIdx",
                            color = -0x10000 + cIdx, threshold = 5,
                            detectionArea = Rect(0, 0, 100, 100),
                            shouldBeDetected = true, priority = cIdx,
                        )
                    }
                    val acts = (0 until 6).map { aIdx ->
                        Click(
                            id = tempId(), eventId = evId, name = "A_${sIdx}_${evIdx}_$aIdx",
                            priority = aIdx, pressDuration = 50L,
                            positionType = Click.PositionType.USER_SELECTED,
                            position = Point(10 + aIdx, 20 + evIdx),
                            clickOnConditionId = null, clickOffset = null,
                        )
                    }
                    ScreenEvent(
                        id = evId, scenarioId = scenario.id, name = "Ev_$evIdx",
                        conditionOperator = AND, priority = evIdx,
                        conditions = conds, actions = acts,
                        enabledOnStart = true, keepDetecting = false, cooldownMs = 0L,
                    )
                }
                dataSource.addCompleteScenario(scenario, events, emptyList())
            }

            val dao = database.scenarioDao()
            // Warmup & exact parity check
            val baselineOverviews = dao.getScenarioOverviews().first().map { it.toDomain() }

            suspend fun loadProjected() = run {
                val scenarios = dao.getAllScenarioEntities()
                val projections = dao.getScenarioOverviewEventProjections()
                val firstIds = projections.mapNotNull { it.firstScreenConditionId }.distinct()
                val firstCondsById = if (firstIds.isEmpty()) emptyMap()
                else firstIds.chunked(900).flatMap { dao.getConditionsByIds(it) }.associateBy { it.id }
                val byScenario = projections.groupBy { it.scenarioId }
                Triple(scenarios, byScenario, firstCondsById)
            }

            val (projScenarios, projByScenario, projFirstConds) = loadProjected()
            assertEquals(baselineOverviews.size, projScenarios.size)
            var baselineCondRows = 0
            baselineOverviews.forEachIndexed { idx, base ->
                val s = projScenarios[idx]
                assertEquals(base.scenario.id.databaseId, s.id)
                assertEquals(base.scenario.name, s.name)
                val rows = projByScenario[s.id].orEmpty()
                val imageRows = rows.filter { it.eventType == EventType.IMAGE_EVENT }
                assertEquals(base.screenEvents.size, imageRows.size)
                assertEquals(base.triggerEventCount, rows.count { it.eventType == EventType.TRIGGER_EVENT })
                base.screenEvents.zip(imageRows).forEach { (bEv, pEv) ->
                    baselineCondRows += bEv.conditionCount
                    assertEquals(bEv.id, pEv.eventId)
                    assertEquals(bEv.name, pEv.eventName)
                    assertEquals(bEv.actionCount, pEv.actionCount)
                    assertEquals(bEv.conditionCount, pEv.screenConditionCount)
                    val expectedFirstId = bEv.firstCondition?.id?.databaseId
                    assertEquals(expectedFirstId, pEv.firstScreenConditionId)
                    if (expectedFirstId != null) {
                        assertEquals(bEv.firstCondition?.name, projFirstConds[expectedFirstId]?.name)
                    }
                }
            }

            val iterations = 20
            val t0 = System.nanoTime()
            repeat(iterations) {
                dao.getScenarioOverviews().first().map { it.toDomain() }
            }
            val baseMs = (System.nanoTime() - t0) / 1_000_000L

            val t1 = System.nanoTime()
            repeat(iterations) {
                loadProjected()
            }
            val projMs = (System.nanoTime() - t1) / 1_000_000L

            println(
                "OVERVIEW_PROJ_BENCH (10s/180e/1440c/1080a x $iterations): " +
                    "hydratedCondRows=$baselineCondRows->${projFirstConds.size} " +
                    "(${"%.2f".format(baselineCondRows.toDouble() / projFirstConds.size.coerceAtLeast(1))}x fewer), " +
                    "hydratedActionIdRows=1080->0 | " +
                    "base=${baseMs}ms | projected=${projMs}ms | speedup=${"%.2f".format(baseMs.toDouble() / projMs.coerceAtLeast(1L))}x"
            )
            assertTrue(projFirstConds.size * 8 == baselineCondRows)
        } finally {
            database.close()
        }
    }
}
