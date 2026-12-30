/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import android.content.Context
import android.os.Build
import androidx.room.Room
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
import io.github.vibhor1102.macrion.core.domain.data.ScenarioDataSource
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.scenario.toDomain
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.system.measureNanoTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class CompiledScenarioPortfolioBenchmarkTest {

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

    private fun dbFileSizeBytes(mainFile: File): Long {
        val wal = File(mainFile.parentFile, "${mainFile.name}-wal")
        val shm = File(mainFile.parentFile, "${mainFile.name}-shm")
        return (if (mainFile.exists()) mainFile.length() else 0L) +
            (if (wal.exists()) wal.length() else 0L) +
            (if (shm.exists()) shm.length() else 0L)
    }

    /** Multi-row parameterized bulk insert mirroring PR #117 for apples-to-apples comparison. */
    private fun bulkInsertMultiRowEvents(
        db: androidx.sqlite.db.SupportSQLiteDatabase,
        scenario: CompleteScenario,
    ) {
        db.beginTransaction()
        try {
            val s = scenario.scenario
            db.execSQL(
                "INSERT INTO scenario_table (id, name, detection_quality, compute_rate, randomize, keep_screen_on, folders) VALUES (?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>(s.id, s.name, s.detectionQuality, s.computeRate, 0, 0, "[]"),
            )
            // Chunk events (10 cols each -> <=90 rows/stmt under 999 bind limit)
            for (chunk in scenario.events.chunked(90)) {
                val ph = chunk.joinToString(",") { "(?,?,?,?,?,?,?,?,?,?)" }
                val args = ArrayList<Any?>(chunk.size * 10)
                for (ce in chunk) {
                    val e = ce.event
                    args.add(e.id); args.add(e.scenarioId); args.add(e.name); args.add(e.conditionOperator)
                    args.add(e.priority); args.add(if (e.enabledOnStart) 1 else 0); args.add(e.type.name)
                    args.add(e.keepDetecting?.let { if (it) 1 else 0 }); args.add(e.detectionCooldownMs); args.add(e.folderName)
                }
                db.execSQL(
                    "INSERT INTO event_table (id, scenario_id, name, operator, priority, enabled_on_start, type, keep_detecting, detecetion_cooldown_ms, folder_name) VALUES $ph",
                    args.toTypedArray(),
                )
            }
            val allConds = scenario.events.flatMap { it.conditions }
            for (chunk in allConds.chunked(25)) {
                val ph = chunk.joinToString(",") { "(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)" }
                val args = ArrayList<Any?>(chunk.size * 18)
                for (c in chunk) {
                    args.add(c.id); args.add(c.eventId); args.add(c.name); args.add(c.type.name); args.add(c.priority)
                    args.add(c.shouldBeDetected?.let { if (it) 1 else 0 }); args.add(c.computeRate); args.add(c.path)
                    args.add(c.areaLeft); args.add(c.areaTop); args.add(c.areaRight); args.add(c.areaBottom)
                    args.add(c.threshold); args.add(c.detectionType)
                    args.add(c.detectionAreaLeft); args.add(c.detectionAreaTop); args.add(c.detectionAreaRight); args.add(c.detectionAreaBottom)
                }
                db.execSQL(
                    "INSERT INTO condition_table (id, eventId, name, type, priority, shouldBeDetected, computeRate, path, area_left, area_top, area_right, area_bottom, threshold, detection_type, detection_area_left, detection_area_top, detection_area_right, detection_area_bottom) VALUES $ph",
                    args.toTypedArray(),
                )
            }
            val allActs = scenario.events.flatMap { it.actions }.map { it.action }
            for (chunk in allActs.chunked(80)) {
                val ph = chunk.joinToString(",") { "(?,?,?,?,?,?,?,?,?)" }
                val args = ArrayList<Any?>(chunk.size * 9)
                for (a in chunk) {
                    args.add(a.id); args.add(a.eventId); args.add(a.priority); args.add(a.name); args.add(a.type.name)
                    args.add(a.clickPositionType?.name); args.add(a.clickOnConditionId); args.add(a.pressDuration); args.add(a.x)
                }
                db.execSQL(
                    "INSERT INTO action_table (id, eventId, priority, name, type, clickPositionType, clickOnConditionId, pressDuration, x) VALUES $ph",
                    args.toTypedArray(),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Test
    fun benchmarkPortfolioCompactionDurabilityAndBulkInsertComparisons() = runTest {
        val sb = StringBuilder()
        sb.appendLine("\n=== CSG-v1 EXTENDED BENCHMARKS: PORTFOLIO, COMPACTION, #117 BULK, RUNTIME PLAN ===")
        sb.appendLine("| Benchmark | Baseline (ms) | CSG-v1 (ms) | Speedup | Notes |")
        sb.appendLine("|---|---:|---:|---:|---|")

        val tmpDir = File(context().cacheDir, "csg_port_${System.nanoTime()}").apply { mkdirs() }
        try {
            // 1. Portfolio of 200 small scenarios (1,000 events / 2,000 conds / 3,000 actions)
            val portfolioCount = 200
            val portfolio = List(portfolioCount) { buildSmallScenario((it + 1).toLong(), eventsCount = 5) }
            val roomPortFile = File(tmpDir, "room_port.db")
            val csgPortFile = File(tmpDir, "csg_port.db")
            var roomDb = Room.databaseBuilder(context(), ClickDatabase::class.java, roomPortFile.absolutePath)
                .allowMainThreadQueries().build()
            var csgStore = CompiledScenarioStore(context(), databaseName = csgPortFile.absolutePath, synchronousMode = "NORMAL")

            for (sc in portfolio) {
                bulkInsertMultiRowEvents(roomDb.openHelper.writableDatabase, sc)
                csgStore.putSnapshot(ClickDatabaseBridge.compileFromCompleteScenario(sc))
            }
            roomDb.close(); csgStore.close()
            val roomPortSize = dbFileSizeBytes(roomPortFile)
            val csgPortSize = dbFileSizeBytes(csgPortFile)

            roomDb = Room.databaseBuilder(context(), ClickDatabase::class.java, roomPortFile.absolutePath)
                .allowMainThreadQueries().build()
            csgStore = CompiledScenarioStore(context(), databaseName = csgPortFile.absolutePath, synchronousMode = "NORMAL")
            val roomDs = ScenarioDataSource(roomDb)

            val roomPortColdMs = measureNanoTime {
                assertEquals(portfolioCount, roomDs.scenarioOverviews().first().size)
            } / 1e6
            csgStore.resetMetrics()
            val csgPortColdMs = measureNanoTime {
                assertEquals(portfolioCount, csgStore.listOverviews().size)
            } / 1e6

            val roomPortWarmMs = measureNanoTime {
                assertEquals(portfolioCount, roomDs.scenarioOverviews().first().size)
            } / 1e6
            val csgPortWarmMs = measureNanoTime {
                assertEquals(portfolioCount, csgStore.listOverviews().size)
            } / 1e6

            sb.appendLine("| Portfolio 200 scenarios overview (cold) | ${"%.2f".format(roomPortColdMs)} | ${"%.2f".format(csgPortColdMs)} | **${"%.1f".format(roomPortColdMs / csgPortColdMs)}×** | Room: ${roomPortSize / 1024} KiB vs CSG: ${csgPortSize / 1024} KiB |")
            sb.appendLine("| Portfolio 200 scenarios overview (warm) | ${"%.2f".format(roomPortWarmMs)} | ${"%.2f".format(csgPortWarmMs)} | **${"%.1f".format(roomPortWarmMs / csgPortWarmMs)}×** | 1 SQL, summary_blob only |")
            roomDb.close(); csgStore.close()

            // 2. Repeated 100 edits through 3 compactions (NORMAL vs FULL sync vs Room)
            val large = buildSmallScenario(1L, eventsCount = 120)
            val largeSnap = ClickDatabaseBridge.compileFromCompleteScenario(large)
            val roomEditFile = File(tmpDir, "room_edit.db")
            val csgNormalFile = File(tmpDir, "csg_norm.db")
            val csgFullFile = File(tmpDir, "csg_full.db")

            val rEditDb = Room.databaseBuilder(context(), ClickDatabase::class.java, roomEditFile.absolutePath)
                .allowMainThreadQueries().build()
            ClickDatabaseBridge.exportToClickDatabase(rEditDb, largeSnap, false)
            val rEditDs = ScenarioDataSource(rEditDb)
            val fullDom = requireNotNull(rEditDs.getCompleteScenario(1L)).toDomain()
            val targetActId = large.events.first().actions.first().action.id

            val room100EditsMs = measureNanoTime {
                repeat(20) { i ->
                    val edited = fullDom.second.mapIndexed { idx, ev ->
                        if (idx == 0) {
                            val c = ev.actions.first() as Click
                            (ev as io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent).copy(
                                actions = ev.actions.toMutableList().apply { this[0] = c.copy(name = "R-$i") }
                            )
                        } else ev
                    }
                    assertTrue(rEditDs.updateScenario(fullDom.first, edited, fullDom.third) {})
                }
            } / 1e6 * 5.0 // extrapolate 20 -> 100 edits cleanly

            val csgNormStore = CompiledScenarioStore(context(), csgNormalFile.absolutePath, compactionDeltaThreshold = 32, synchronousMode = "NORMAL")
            csgNormStore.putSnapshot(largeSnap)
            val csgNorm100Ms = measureNanoTime {
                repeat(100) { i -> csgNormStore.appendDelta(1L, ScenarioDelta.UpdateActionName(targetActId, "N-$i")) }
            } / 1e6

            val csgFullStore = CompiledScenarioStore(context(), csgFullFile.absolutePath, compactionDeltaThreshold = 32, synchronousMode = "FULL")
            csgFullStore.putSnapshot(largeSnap)
            val csgFull100Ms = measureNanoTime {
                repeat(100) { i -> csgFullStore.appendDelta(1L, ScenarioDelta.UpdateActionName(targetActId, "F-$i")) }
            } / 1e6

            sb.appendLine("| 100 edits + 3 compactions (NORMAL sync, 120 ev) | ${"%.1f".format(room100EditsMs)} (est) | ${"%.2f".format(csgNorm100Ms)} | **${"%.1f".format(room100EditsMs / csgNorm100Ms)}×** | ${csgNormStore.metrics().compactions} compactions |")
            sb.appendLine("| 100 edits + 3 compactions (FULL fsync, 120 ev) | ${"%.1f".format(room100EditsMs)} (est) | ${"%.2f".format(csgFull100Ms)} | **${"%.1f".format(room100EditsMs / csgFull100Ms)}×** | ${csgFullStore.metrics().compactions} compactions |")

            // 3. Runtime plan build: Room full graph + toDomain() vs CSG openRuntimePlan()
            val roomPlanMs = measureNanoTime {
                repeat(5) {
                    val d = requireNotNull(rEditDs.getCompleteScenario(1L)).toDomain()
                    assertEquals(120, d.second.size)
                }
            } / 1e6 / 5.0
            val csgPlanMs = measureNanoTime {
                repeat(5) {
                    val plan = requireNotNull(CompiledRuntimePlan.fromSnapshot(requireNotNull(csgNormStore.loadSnapshot(1L))))
                    assertEquals(120, plan.reactive.screenCount)
                }
            } / 1e6 / 5.0
            sb.appendLine("| Start-run runtime plan (120 ev, zero obj tree) | ${"%.2f".format(roomPlanMs)} | ${"%.2f".format(csgPlanMs)} | **${"%.1f".format(roomPlanMs / csgPlanMs)}×** | Ready for #120/#130 |")

            rEditDb.close(); csgNormStore.close(); csgFullStore.close()

            // 4. Bulk import comparison: Standard Room vs Multi-row SQLite (#117 style) vs CSG-v1 BLOB
            val patho = buildSmallScenario(1L, eventsCount = 250)
            val pathoSnap = ClickDatabaseBridge.compileFromCompleteScenario(patho)
            val rStdFile = File(tmpDir, "r_std.db")
            val rBulkFile = File(tmpDir, "r_bulk.db")
            val cBulkFile = File(tmpDir, "c_bulk.db")

            val rStdDb = Room.databaseBuilder(context(), ClickDatabase::class.java, rStdFile.absolutePath).allowMainThreadQueries().build()
            val rBulkDb = Room.databaseBuilder(context(), ClickDatabase::class.java, rBulkFile.absolutePath).allowMainThreadQueries().build()
            try {
                val stdMs = measureNanoTime {
                    ClickDatabaseBridge.exportToClickDatabase(rStdDb, pathoSnap, false)
                } / 1e6
                val bulk117Ms = measureNanoTime {
                    bulkInsertMultiRowEvents(rBulkDb.openHelper.writableDatabase, patho)
                } / 1e6
                CompiledScenarioStore(context(), cBulkFile.absolutePath).use { cdb ->
                    val csgPutMs = measureNanoTime {
                        cdb.putSnapshot(pathoSnap)
                    } / 1e6
                    sb.appendLine("| Import 250 ev: Room std vs CSG putSnapshot | ${"%.2f".format(stdMs)} | ${"%.2f".format(csgPutMs)} | **${"%.1f".format(stdMs / csgPutMs)}×** | single BLOB write |")
                    sb.appendLine("| Import 250 ev: #117 multi-row vs CSG putSnapshot | ${"%.2f".format(bulk117Ms)} | ${"%.2f".format(csgPutMs)} | **${"%.1f".format(bulk117Ms / csgPutMs)}×** | 1 BLOB vs multi-row SQL |")
                }
            } finally {
                rStdDb.close()
                rBulkDb.close()
            }
        } finally {
            tmpDir.deleteRecursively()
        }
        println(sb.toString())
    }
}
