/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import android.content.Context
import android.os.Build
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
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
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.core.database.entity.ScenarioEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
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
class CompiledScenarioPortfolioBenchmarkTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun buildSmallScenario(id: Long, eventsCount: Int = 5): CompleteScenario {
        val baseEv = id * 1_000L
        val baseCond = id * 10_000L
        val baseAct = id * 10_000L
        val events = List(eventsCount) { e ->
            val evId = baseEv + e + 1L
            val conds = List(2) { c ->
                ConditionEntity(
                    id = baseCond + e * 2L + c + 1L,
                    eventId = evId,
                    name = "C$e-$c",
                    type = ConditionType.ON_IMAGE_DETECTED,
                    priority = c,
                    shouldBeDetected = true,
                    path = "assets/shared_${(id + c) % 40}.png",
                    areaLeft = 0, areaTop = 0, areaRight = 80, areaBottom = 80,
                    threshold = 5, detectionType = 1,
                    detectionAreaLeft = 0, detectionAreaTop = 0, detectionAreaRight = 1080, detectionAreaBottom = 2400,
                )
            }
            val acts = List(3) { a ->
                CompleteActionEntity(
                    ActionEntity(
                        id = baseAct + e * 3L + a + 1L,
                        eventId = evId,
                        priority = a,
                        name = "A$e-$a",
                        type = ActionType.CLICK,
                        clickPositionType = ClickPositionType.ON_DETECTED_CONDITION,
                        clickOnConditionId = conds[a % conds.size].id,
                        pressDuration = 50L,
                    )
                )
            }
            CompleteEventEntity(
                event = EventEntity(evId, id, "Ev $e", 1, e, true, EventType.IMAGE_EVENT, false, 50L, null),
                actions = acts,
                conditions = conds,
            )
        }
        return CompleteScenario(
            scenario = ScenarioEntity(id = id, name = "Scenario %03d".format(id), detectionQuality = 700),
            events = events,
            counters = listOf(CountersEntity("c0", id, 0.0)),
        )
    }

    @Test
    fun compareGraphInsertsWithIdenticalPersistedRows() = runTest {
        val complete = buildSmallScenario(1L, eventsCount = 120)
        val root = temporary.newFolder()
        val room = Room.databaseBuilder(context(), ClickDatabase::class.java, File(root, "room.db").absolutePath)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .allowMainThreadQueries()
            .build()
        room.useRoom {
            CompiledScenarioStore(context(), File(root, "csg.db").absolutePath).use { csg ->
                room.openHelper.writableDatabase.execSQL("PRAGMA synchronous=FULL")
                room.withTransaction {
                    room.openHelper.writableDatabase.query("PRAGMA synchronous").use {
                        check(it.moveToFirst())
                        assertEquals(2, it.getInt(0))
                    }
                }
                assertEquals(2, csg.writerSynchronousModeForTest())
                val roomNs = measureNanoTime {
                    ClickDatabaseBridge.insertIntoRoom(room, complete, assignNewScenarioId = false)
                }
                val csgNs = measureNanoTime {
                    csg.putSnapshot(ClickDatabaseBridge.compileFromCompleteScenario(complete))
                }
                val expected = RoomScenarioState(complete, null).fingerprint()
                val actualRoom = room.withTransaction { room.readRoomScenario(1L)!! }.fingerprint()
                val actualCsg = RoomScenarioState(ClickDatabaseBridge.materializeCompleteScenario(csg.loadSnapshot(1L)!!), null).fingerprint()
                assertEquals(expected, actualRoom)
                assertEquals(expected, actualCsg)
                println("120-event graph insertion from the same entities (open databases, FULL): Room %.2f ms, CSG %.2f ms"
                    .format(Locale.ROOT, roomNs / 1e6, csgNs / 1e6))
            }
        }
    }
}
