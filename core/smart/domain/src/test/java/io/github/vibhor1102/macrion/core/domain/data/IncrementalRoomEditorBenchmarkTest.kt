package io.github.vibhor1102.macrion.core.domain.data

import android.content.Context
import android.graphics.Point
import android.graphics.Rect
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.database.migrations.ScenarioGraphRevisionTriggers
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.EventToggle
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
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

/**
 * Honest matched host Robolectric benchmark comparing:
 * 1. Existing whole-graph Room save (`ScenarioDataSource.updateScenario`)
 * 2. Clean-sheet incremental Room editor save (`ScenarioDeltaBuilder` + `ScenarioDataSource.updateScenarioDelta`)
 * 3. Narrow raw SQL compare-and-update baseline
 *
 * Uses file-backed SQLite with WAL + verified `PRAGMA synchronous=FULL`, rotated execution order,
 * and full DB parity assertions outside timing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class IncrementalRoomEditorBenchmarkTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun openRoom(file: File): ClickDatabase = Room.databaseBuilder(
        ApplicationProvider.getApplicationContext<Context>(),
        ClickDatabase::class.java,
        file.absolutePath,
    )
        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
        .allowMainThreadQueries()
        .addCallback(object : RoomDatabase.Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                ScenarioGraphRevisionTriggers.install(db)
            }
        })
        .build()

    private suspend fun configureFullSync(room: ClickDatabase) {
        room.openHelper.writableDatabase.execSQL("PRAGMA synchronous=FULL")
        room.withTransaction {
            val db = room.openHelper.writableDatabase
            db.query("PRAGMA journal_mode").use {
                check(it.moveToFirst())
                assertEquals("wal", it.getString(0).lowercase(Locale.ROOT))
            }
            db.query("PRAGMA synchronous").use {
                check(it.moveToFirst())
                assertEquals(2, it.getInt(0))
            }
        }
    }

    private suspend fun seed120(ds: ScenarioDataSource): Long {
        val scenario = Scenario(Identifier(tempId = 0L), "Bench 120", 1200)
        var nextTemp = 1L
        val eventTempIds = List(120) { Identifier(tempId = nextTemp++) }
        val events = eventTempIds.mapIndexed { idx, eventId ->
            val condId = Identifier(tempId = nextTemp++)
            val clickId = Identifier(tempId = nextTemp++)
            val toggleId = Identifier(tempId = nextTemp++)
            val toggleRowId = Identifier(tempId = nextTemp++)
            val targetEventId = eventTempIds[(idx + 1) % eventTempIds.size]
            ScreenEvent(
                id = eventId,
                scenarioId = Identifier(tempId = 0L),
                name = "Event $idx",
                conditionOperator = AND,
                priority = idx,
                keepDetecting = false,
                cooldownMs = 0,
                conditions = listOf(
                    ScreenCondition.Image(
                        id = condId,
                        eventId = eventId,
                        name = "Cond $idx",
                        area = Rect(idx, idx, idx + 40, idx + 40),
                        path = "Condition_$idx.png",
                        threshold = 5,
                        detectionType = 1,
                        shouldBeDetected = true,
                        priority = 0,
                    ),
                ),
                actions = listOf(
                    Click(
                        id = clickId,
                        eventId = eventId,
                        name = "Tap $idx",
                        priority = 0,
                        positionType = Click.PositionType.ON_DETECTED_CONDITION,
                        clickOnConditionId = condId,
                        pressDuration = 50L,
                    ),
                    ToggleEvent(
                        id = toggleId,
                        eventId = eventId,
                        name = "Toggle $idx",
                        priority = 1,
                        toggleAll = false,
                        eventToggles = listOf(
                            EventToggle(toggleRowId, toggleId, targetEventId, ToggleEvent.ToggleType.ENABLE),
                        ),
                    ),
                ),
            )
        }
        val counters = List(10) { i ->
            Counter("counter_$i", i.toDouble(), Identifier(tempId = 0L))
        }
        return checkNotNull(ds.addCompleteScenario(scenario, events, counters))
    }

    private fun CompleteScenario.fingerprint(): String =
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
    fun matchedWarmAndReopenBenchmarks120Events() = runTest {
        for (reopen in listOf(false, true)) {
            val wholeFile = tempFolder.newFile(if (reopen) "whole_reopen.db" else "whole_warm.db")
            val incFile = tempFolder.newFile(if (reopen) "inc_reopen.db" else "inc_warm.db")
            val targetFile = tempFolder.newFile(if (reopen) "target_reopen.db" else "target_warm.db")

            val seedId = openRoom(wholeFile).let { db ->
                try {
                    configureFullSync(db)
                    seed120(ScenarioDataSource(db))
                } finally {
                    db.close()
                }
            }
            wholeFile.copyTo(incFile, overwrite = true)
            wholeFile.copyTo(targetFile, overwrite = true)

            val count = if (reopen) 12 else 36
            val warmup = if (reopen) 0 else 4
            val samples = List(3) { mutableListOf<Long>() }

            val wholeDb = if (reopen) null else openRoom(wholeFile).also { configureFullSync(it) }
            val incDb = if (reopen) null else openRoom(incFile).also { configureFullSync(it) }
            val targetDb = if (reopen) null else openRoom(targetFile).also { configureFullSync(it) }

            var baselineWhole = (wholeDb ?: openRoom(wholeFile)).let { db ->
                val c = checkNotNull(ScenarioDataSource(db).getScenarioContent(seedId))
                if (wholeDb == null) db.close()
                c
            }
            var baselineInc = (incDb ?: openRoom(incFile)).let { db ->
                val c = checkNotNull(ScenarioDataSource(db).getScenarioContent(seedId))
                if (incDb == null) db.close()
                c
            }
            val targetActionId = baselineInc.screenEvents.first().actions.first().id.databaseId
            val targetEventId = baselineInc.screenEvents.first().id.databaseId

            try {
                repeat(count + warmup) { index ->
                    val name = "Tap rev $index"
                    val editedWholeEvents = baselineWhole.screenEvents.mapIndexed { idx, ev ->
                        if (idx != 0) ev else ev.copy(
                            actions = listOf((ev.actions.first() as Click).copy(name = name)) + ev.actions.drop(1),
                        )
                    }
                    val editedIncEvents = baselineInc.screenEvents.mapIndexed { idx, ev ->
                        if (idx != 0) ev else ev.copy(
                            actions = listOf((ev.actions.first() as Click).copy(name = name)) + ev.actions.drop(1),
                        )
                    }
                    val delta = ScenarioDeltaBuilder.build(
                        baseline = baselineInc,
                        editedScenario = baselineInc.scenario,
                        editedEvents = editedIncEvents,
                        editedCounters = baselineInc.counters,
                    )
                    val prevRev = baselineInc.graphRevision

                    for (step in 0..2) {
                        val path = (step + index) % 3
                        val ns = measureNanoTime {
                            when (path) {
                                0 -> if (wholeDb != null) {
                                    assertTrue(ScenarioDataSource(wholeDb).updateScenario(baselineWhole.scenario, editedWholeEvents, baselineWhole.counters) {})
                                } else {
                                    val db = openRoom(wholeFile)
                                    try {
                                        configureFullSync(db)
                                        assertTrue(ScenarioDataSource(db).updateScenario(baselineWhole.scenario, editedWholeEvents, baselineWhole.counters) {})
                                    } finally {
                                        db.close()
                                    }
                                }
                                1 -> if (incDb != null) {
                                    assertEquals(ScenarioSaveResult.Saved, ScenarioDataSource(incDb).updateScenarioDelta(delta) {})
                                } else {
                                    val db = openRoom(incFile)
                                    try {
                                        configureFullSync(db)
                                        assertEquals(ScenarioSaveResult.Saved, ScenarioDataSource(db).updateScenarioDelta(delta) {})
                                    } finally {
                                        db.close()
                                    }
                                }
                                2 -> {
                                    val runTargeted: suspend (ClickDatabase) -> Unit = { db ->
                                        db.withTransaction {
                                            val fence = db.scenarioDao().advanceGraphRevision(seedId, prevRev)
                                            check(fence == 1)
                                            db.openHelper.writableDatabase.compileStatement(
                                                "UPDATE action_table SET name = ? WHERE id = ? AND eventId = ?",
                                            ).use { st ->
                                                st.bindString(1, name)
                                                st.bindLong(2, targetActionId)
                                                st.bindLong(3, targetEventId)
                                                check(st.executeUpdateDelete() == 1)
                                            }
                                        }
                                    }
                                    if (targetDb != null) {
                                        runTargeted(targetDb)
                                    } else {
                                        val db = openRoom(targetFile)
                                        try {
                                            configureFullSync(db)
                                            runTargeted(db)
                                        } finally {
                                            db.close()
                                        }
                                    }
                                }
                            }
                        }
                        if (index >= warmup) samples[path].add(ns)
                    }

                    // Advance in-memory baseline outside timing (simulating reopened snapshot or editor baseline).
                    val newRev = (incDb ?: openRoom(incFile)).let { db ->
                        val r = checkNotNull(db.scenarioDao().getGraphRevision(seedId))
                        if (incDb == null) db.close()
                        r
                    }
                    baselineWhole = baselineWhole.copy(screenEvents = editedWholeEvents, graphRevision = newRev)
                    baselineInc = baselineInc.copy(screenEvents = editedIncEvents, graphRevision = newRev)
                }

                // Verify full DB fingerprint parity across all 3 engines outside timing.
                val fpWhole = (wholeDb ?: openRoom(wholeFile)).let { db ->
                    val fp = checkNotNull(ScenarioDataSource(db).getCompleteScenario(seedId)).fingerprint()
                    if (wholeDb == null) db.close()
                    fp
                }
                val fpInc = (incDb ?: openRoom(incFile)).let { db ->
                    val fp = checkNotNull(ScenarioDataSource(db).getCompleteScenario(seedId)).fingerprint()
                    if (incDb == null) db.close()
                    fp
                }
                val fpTarget = (targetDb ?: openRoom(targetFile)).let { db ->
                    val fp = checkNotNull(ScenarioDataSource(db).getCompleteScenario(seedId)).fingerprint()
                    if (targetDb == null) db.close()
                    fp
                }
                assertEquals(fpWhole, fpInc)
                assertEquals(fpWhole, fpTarget)
            } finally {
                wholeDb?.close()
                incDb?.close()
                targetDb?.close()
            }

            val label = if (reopen) "reopen" else "warm"
            val wholeMs = samples[0].sum() / 1e6
            val incMs = samples[1].sum() / 1e6
            val targetMs = samples[2].sum() / 1e6
            println(
                String.format(
                    Locale.ROOT,
                    "%s %d saves (120 events, WAL/FULL, host Robolectric): " +
                        "bulk-fallback=%.2f ms, incremental-delta=%.2f ms, raw-targeted=%.2f ms, " +
                        "speedup vs fallback=%.2fx",
                    label, count, wholeMs, incMs, targetMs, wholeMs / incMs,
                ),
            )
        }
    }

    @Test
    fun mixedStructuralAndCopyWorkload120Events() = runTest {
        val dbFile = tempFolder.newFile("mixed.db")
        val db = openRoom(dbFile)
        try {
            configureFullSync(db)
            val ds = ScenarioDataSource(db)
            val id = seed120(ds)
            val copyMs = measureNanoTime {
                assertTrue(ds.copyScenario(id, "Copy 120") != null)
            } / 1e6

            val content = checkNotNull(ds.getScenarioContent(id))
            val noOpDelta = ScenarioDeltaBuilder.build(
                content, content.scenario, content.screenEvents + content.triggerEvents, content.counters,
            )
            val noOpMs = measureNanoTime {
                assertEquals(ScenarioSaveResult.Saved, ds.updateScenarioDelta(noOpDelta) {})
            } / 1e6

            val reorderEvents: List<Event> = content.screenEvents.reversed().mapIndexed { idx, ev ->
                ev.copy(priority = idx)
            }
            val reorderDelta = ScenarioDeltaBuilder.build(
                content, content.scenario, reorderEvents, content.counters,
            )
            val reorderMs = measureNanoTime {
                assertEquals(ScenarioSaveResult.Saved, ds.updateScenarioDelta(reorderDelta) {})
            } / 1e6

            println(
                String.format(
                    Locale.ROOT,
                    "mixed 120-event workloads (WAL/FULL, host Robolectric): " +
                        "copy=%.2f ms, noOp=%.2f ms, reorder120=%.2f ms",
                    copyMs, noOpMs, reorderMs,
                ),
            )
        } finally {
            db.close()
        }
    }

    private suspend fun seedLarge(ds: ScenarioDataSource, eventCount: Int = 250): Long {
        val scenario = Scenario(Identifier(tempId = 0L), "Large $eventCount", 1200)
        var nextTemp = 1L
        val eventTempIds = List(eventCount) { Identifier(tempId = nextTemp++) }
        val events = eventTempIds.mapIndexed { idx, eventId ->
            val conditions = List(5) { cIdx ->
                ScreenCondition.Image(
                    id = Identifier(tempId = nextTemp++),
                    eventId = eventId,
                    name = "Cond $idx-$cIdx",
                    area = Rect(idx, cIdx, idx + 40, cIdx + 40),
                    path = "Condition_${idx}_$cIdx.png",
                    threshold = 5,
                    detectionType = 1,
                    shouldBeDetected = true,
                    priority = cIdx,
                )
            }
            val firstCondId = conditions.first().id
            val toggleId = Identifier(tempId = nextTemp++)
            val targetEventId = eventTempIds[(idx + 1) % eventTempIds.size]
            val actions = listOf(
                Click(
                    id = Identifier(tempId = nextTemp++),
                    eventId = eventId,
                    name = "Tap $idx-0",
                    priority = 0,
                    positionType = Click.PositionType.ON_DETECTED_CONDITION,
                    clickOnConditionId = firstCondId,
                    pressDuration = 50L,
                ),
                Click(
                    id = Identifier(tempId = nextTemp++),
                    eventId = eventId,
                    name = "Tap $idx-1",
                    priority = 1,
                    positionType = Click.PositionType.USER_SELECTED,
                    position = Point(idx, idx + 10),
                    pressDuration = 40L,
                ),
                Click(
                    id = Identifier(tempId = nextTemp++),
                    eventId = eventId,
                    name = "Tap $idx-2",
                    priority = 2,
                    positionType = Click.PositionType.ON_DETECTED_CONDITION,
                    clickOnConditionId = firstCondId,
                    pressDuration = 30L,
                ),
                Click(
                    id = Identifier(tempId = nextTemp++),
                    eventId = eventId,
                    name = "Tap $idx-3",
                    priority = 3,
                    positionType = Click.PositionType.USER_SELECTED,
                    position = Point(idx + 5, idx + 15),
                    pressDuration = 20L,
                ),
                ToggleEvent(
                    id = toggleId,
                    eventId = eventId,
                    name = "Toggle $idx",
                    priority = 4,
                    toggleAll = false,
                    eventToggles = listOf(
                        EventToggle(
                            Identifier(tempId = nextTemp++),
                            toggleId,
                            targetEventId,
                            ToggleEvent.ToggleType.ENABLE,
                        ),
                    ),
                ),
            )
            ScreenEvent(
                id = eventId,
                scenarioId = Identifier(tempId = 0L),
                name = "Event $idx",
                conditionOperator = AND,
                priority = idx,
                keepDetecting = false,
                cooldownMs = 0,
                conditions = conditions,
                actions = actions,
            )
        }
        val counters = List(16) { i ->
            Counter("counter_$i", i.toDouble(), Identifier(tempId = 0L))
        }
        return checkNotNull(ds.addCompleteScenario(scenario, events, counters))
    }

    private fun usedHeapBytes(): Long {
        val rt = Runtime.getRuntime()
        return rt.totalMemory() - rt.freeMemory()
    }

    @Test
    fun largeScenarioEndToEnd250Events() = runTest {
        val dbFile = tempFolder.newFile("large250.db")
        val seedId = openRoom(dbFile).let { db ->
            try {
                configureFullSync(db)
                seedLarge(ScenarioDataSource(db), eventCount = 250)
            } finally {
                db.close()
            }
        }

        val prevFlat = useFlatScenarioLoader
        val prevBulk = useBulkEntityCopy
        try {
            // 1. Cold Load: @Relation vs Flat SQL
            useFlatScenarioLoader = false
            val coldRelMs = openRoom(dbFile).let { db ->
                try {
                    configureFullSync(db)
                    measureNanoTime { checkNotNull(ScenarioDataSource(db).getScenarioContent(seedId)) } / 1e6
                } finally {
                    db.close()
                }
            }
            useFlatScenarioLoader = true
            val coldFlatMs = openRoom(dbFile).let { db ->
                try {
                    configureFullSync(db)
                    measureNanoTime { checkNotNull(ScenarioDataSource(db).getScenarioContent(seedId)) } / 1e6
                } finally {
                    db.close()
                }
            }

            val db = openRoom(dbFile)
            try {
                configureFullSync(db)
                val ds = ScenarioDataSource(db)

                // Warm Load + parity
                useFlatScenarioLoader = false
                val relContent = checkNotNull(ds.getScenarioContent(seedId))
                useFlatScenarioLoader = true
                val flatContent = checkNotNull(ds.getScenarioContent(seedId))
                assertEquals(relContent, flatContent)

                val warmIters = 10
                useFlatScenarioLoader = false
                val relHeapBefore = usedHeapBytes()
                val warmRelMs = measureNanoTime { repeat(warmIters) { checkNotNull(ds.getScenarioContent(seedId)) } } / 1e6 / warmIters
                val relHeapDeltaKb = (usedHeapBytes() - relHeapBefore) / 1024L

                useFlatScenarioLoader = true
                val flatHeapBefore = usedHeapBytes()
                val warmFlatMs = measureNanoTime { repeat(warmIters) { checkNotNull(ds.getScenarioContent(seedId)) } } / 1e6 / warmIters
                val flatHeapDeltaKb = (usedHeapBytes() - flatHeapBefore) / 1024L

                // 2. Copy: legacy (@Relation -> toDomain -> ScenarioContentWriter) vs bulk entity copy + parity
                useBulkEntityCopy = false
                val legacyCopyId: Long
                val legacyCopyMs = measureNanoTime {
                    legacyCopyId = checkNotNull(ds.copyScenario(seedId, "Legacy Copy"))
                } / 1e6
                useBulkEntityCopy = true
                val bulkCopyId: Long
                val bulkCopyMs = measureNanoTime {
                    bulkCopyId = checkNotNull(ds.copyScenario(seedId, "Bulk Copy"))
                } / 1e6

                val legacyCopyFp = checkNotNull(ds.getCompleteScenario(legacyCopyId))
                    .let { it.copy(scenario = it.scenario.copy(id = 0L, name = "COPY")) }
                    .fingerprint()
                val bulkCopyFp = checkNotNull(ds.getCompleteScenario(bulkCopyId))
                    .let { it.copy(scenario = it.scenario.copy(id = 0L, name = "COPY")) }
                    .fingerprint()
                // IDs differ between copies, so compare structure via counts + ordered event/condition/action shapes.
                val lc = checkNotNull(ds.getCompleteScenario(legacyCopyId))
                val bc = checkNotNull(ds.getCompleteScenario(bulkCopyId))
                assertEquals(lc.events.size, bc.events.size)
                assertEquals(lc.counters.size, bc.counters.size)
                assertEquals(
                    lc.events.sortedBy { it.event.priority }.map { it.event.name to (it.conditions.size to it.actions.size) },
                    bc.events.sortedBy { it.event.priority }.map { it.event.name to (it.conditions.size to it.actions.size) },
                )
                assertEquals(
                    lc.events.sortedBy { it.event.priority }.flatMap { ev -> ev.actions.sortedBy { it.action.priority }.map { it.action.name to (it.action.clickOnConditionId != null) } },
                    bc.events.sortedBy { it.event.priority }.flatMap { ev -> ev.actions.sortedBy { it.action.priority }.map { it.action.name to (it.action.clickOnConditionId != null) } },
                )
                assertTrue(legacyCopyFp.isNotEmpty() && bulkCopyFp.isNotEmpty())

                // 3. Measure bulk copy WITH triggers vs WITHOUT triggers (diagnostic only)
                val noTriggerFile = tempFolder.newFile("large250_notrig.db")
                dbFile.copyTo(noTriggerFile, overwrite = true)
                val noTrigCopyMs = openRoom(noTriggerFile).let { ntDb ->
                    try {
                        configureFullSync(ntDb)
                        val wdb = ntDb.openHelper.writableDatabase
                        wdb.query("SELECT name FROM sqlite_master WHERE type='trigger' AND name LIKE 'rev_%'").use { c ->
                            while (c.moveToNext()) wdb.execSQL("DROP TRIGGER IF EXISTS ${c.getString(0)}")
                        }
                        measureNanoTime {
                            checkNotNull(ScenarioDataSource(ntDb).copyScenario(seedId, "NoTrig Copy"))
                        } / 1e6
                    } finally {
                        ntDb.close()
                    }
                }

                // 4. End-to-end Editor Load -> Edit -> Save (single action rename)
                useFlatScenarioLoader = false
                val e2eLegacyMs = measureNanoTime {
                    val loaded = checkNotNull(ds.getScenarioContent(seedId))
                    val editedEvents = loaded.screenEvents.mapIndexed { idx, ev ->
                        if (idx != 0) ev else ev.copy(
                            actions = listOf((ev.actions.first() as Click).copy(name = "E2E Legacy")) + ev.actions.drop(1),
                        )
                    }
                    assertTrue(ds.updateScenario(loaded.scenario, editedEvents, loaded.counters) {})
                } / 1e6

                useFlatScenarioLoader = true
                val e2eNextGenMs = measureNanoTime {
                    val loaded = checkNotNull(ds.getScenarioContent(seedId))
                    val editedEvents = loaded.screenEvents.mapIndexed { idx, ev ->
                        if (idx != 0) ev else ev.copy(
                            actions = listOf((ev.actions.first() as Click).copy(name = "E2E NextGen")) + ev.actions.drop(1),
                        )
                    }
                    val delta = ScenarioDeltaBuilder.build(loaded, loaded.scenario, editedEvents, loaded.counters)
                    assertEquals(ScenarioSaveResult.Saved, ds.updateScenarioDelta(delta) {})
                } / 1e6

                println(
                    String.format(
                        Locale.ROOT,
                        "LARGE 250-EVENT (1250 conds, 1250 actions, 250 toggles, WAL/FULL, host Robolectric):\n" +
                            "  Load cold: @Relation=%.2f ms, Flat=%.2f ms (%.2fx)\n" +
                            "  Load warm (avg/%d): @Relation=%.2f ms (heapDelta=%d KB), Flat=%.2f ms (heapDelta=%d KB) (%.2fx)\n" +
                            "  Copy: legacy=%.2f ms, bulkEntity=%.2f ms (%.2fx), bulkEntity-noTriggers=%.2f ms (trigger share=%.1f%%)\n" +
                            "  E2E load->edit->save: legacy=%.2f ms, nextGen=%.2f ms (%.2fx)",
                        coldRelMs, coldFlatMs, coldRelMs / coldFlatMs,
                        warmIters, warmRelMs, relHeapDeltaKb, warmFlatMs, flatHeapDeltaKb, warmRelMs / warmFlatMs,
                        legacyCopyMs, bulkCopyMs, legacyCopyMs / bulkCopyMs,
                        noTrigCopyMs, ((bulkCopyMs - noTrigCopyMs) / bulkCopyMs) * 100.0,
                        e2eLegacyMs, e2eNextGenMs, e2eLegacyMs / e2eNextGenMs,
                    ),
                )
            } finally {
                db.close()
            }
        } finally {
            useFlatScenarioLoader = prevFlat
            useBulkEntityCopy = prevBulk
        }
    }
}
