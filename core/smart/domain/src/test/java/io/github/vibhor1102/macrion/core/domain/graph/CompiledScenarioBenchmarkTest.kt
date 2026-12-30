/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import android.content.Context
import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.gesture.SwipeNode
import io.github.vibhor1102.macrion.core.base.gesture.SwipePath
import io.github.vibhor1102.macrion.core.base.gesture.SwipePoint
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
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
class CompiledScenarioBenchmarkTest {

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

    private suspend fun medianMsSuspend(iterations: Int, block: suspend () -> Unit): Double {
        val samples = DoubleArray(iterations) {
            val start = System.nanoTime()
            block()
            (System.nanoTime() - start) / 1_000_000.0
        }
        samples.sort()
        return samples[iterations / 2]
    }

    @Test
    fun benchmarkRoomVsCompiledScenarioStoreOnIdenticalData() = runTest {
        val profiles = listOf(
            ScenarioProfile("Small", eventCount = 5, condsPerEvent = 2, actionsPerEvent = 3, uniqueAssets = 4, counterCount = 2),
            ScenarioProfile("Large", eventCount = 120, condsPerEvent = 3, actionsPerEvent = 4, uniqueAssets = 24, counterCount = 20),
            ScenarioProfile("Pathological", eventCount = 250, condsPerEvent = 4, actionsPerEvent = 4, uniqueAssets = 32, counterCount = 100),
        )

        val sb = StringBuilder()
        sb.appendLine("\n=== MATCHED REAL ROOM/SQLITE (WAL) vs CSG-v1 BENCHMARK ===")
        sb.appendLine("| Profile | Operation | Room (ms) | CSG-v1 (ms) | Speedup | Notes |")
        sb.appendLine("|---|---|---:|---:|---:|---|")

        for (profile in profiles) {
            val tmpDir = File(context().cacheDir, "csg_bench_${profile.label}_${System.nanoTime()}").apply { mkdirs() }
            val roomFile = File(tmpDir, "room.db")
            val csgFile = File(tmpDir, "csg.db")
            val scenarioData = buildSyntheticScenario(1L, profile)
            val compiled = ClickDatabaseBridge.compileFromCompleteScenario(scenarioData)
            val csgBytes = compiled.encode().size

            var roomDb = Room.databaseBuilder(context(), ClickDatabase::class.java, roomFile.absolutePath)
                .allowMainThreadQueries()
                .build()
            var csgStore = CompiledScenarioStore(context(), databaseName = csgFile.absolutePath)

            try {
                // Seed identical data into both stores
                ClickDatabaseBridge.exportToClickDatabase(roomDb, compiled, assignNewScenarioId = false)
                csgStore.putSnapshot(compiled)

                // Reopen cold handles so on-disk sizes reflect flushed databases
                roomDb.close()
                csgStore.close()
                val roomDiskBytes = dbFileSizeBytes(roomFile)
                val csgDiskBytes = dbFileSizeBytes(csgFile)
                roomDb = Room.databaseBuilder(context(), ClickDatabase::class.java, roomFile.absolutePath)
                    .allowMainThreadQueries()
                    .build()
                csgStore = CompiledScenarioStore(context(), databaseName = csgFile.absolutePath)
                val roomDs = ScenarioDataSource(roomDb)

                // 1. Cold App Open / Overview
                val roomOverviewColdNs = measureNanoTime {
                    val overviews = roomDs.scenarioOverviews().first()
                    assertEquals(1, overviews.size)
                }
                csgStore.resetMetrics()
                val csgOverviewColdNs = measureNanoTime {
                    val overviews = csgStore.listOverviews()
                    assertEquals(1, overviews.size)
                }
                val csgOverviewMetrics = csgStore.metrics()

                // Warm overview
                val roomOverviewWarmMs = medianMsSuspend(5) {
                    roomDs.scenarioOverviews().first()
                }
                val csgOverviewWarmMs = medianMsSuspend(5) {
                    csgStore.listOverviews()
                }

                // 2. Full Graph Load + Runtime Index
                val roomLoadMs = medianMsSuspend(5) {
                    val c = requireNotNull(roomDs.getCompleteScenario(1L))
                    val d = c.toDomain()
                    assertEquals(profile.eventCount, d.second.size)
                }
                csgStore.resetMetrics()
                val csgLoadMs = medianMsSuspend(5) {
                    val snap = requireNotNull(csgStore.loadSnapshot(1L))
                    val idx = snap.runtimeIndex
                    assertEquals(profile.eventCount, idx.screenEventOrder.size + idx.triggerEventOrder.size)
                }

                // 3. Lazy Editor Open (header + first event)
                val csgLazyMs = medianMsSuspend(5) {
                    val handle = requireNotNull(csgStore.openLazy(1L))
                    val snap = handle.snapshot()
                    val first = ClickDatabaseBridge.materializeEvent(snap, 0)
                    assertTrue(first.conditions.isNotEmpty())
                }

                // 4. Single Incremental Edit + Save (rename 1 action)
                val fullDomain = requireNotNull(roomDs.getCompleteScenario(1L)).toDomain()
                val editedEvents = fullDomain.second.mapIndexed { idx, ev ->
                    if (idx == 0) {
                        val firstAct = ev.actions.first() as Click
                        val updatedActs = ev.actions.toMutableList().apply {
                            this[0] = firstAct.copy(name = "Renamed Action")
                        }
                        ev.copyEvent(updatedActs)
                    } else ev
                }
                val roomEditMs = medianMsSuspend(3) {
                    val ok = roomDs.updateScenario(fullDomain.first, editedEvents, fullDomain.third) {}
                    assertTrue(ok)
                }
                val targetActionId = scenarioData.events.first().actions.first().action.id
                csgStore.resetMetrics()
                val csgEditMs = medianMsSuspend(3) {
                    csgStore.appendDelta(1L, ScenarioDelta.UpdateActionName(targetActionId, "Renamed Action"))
                }
                val csgEditMetrics = csgStore.metrics()

                // 5. Copy Scenario
                var copyId = 2L
                val roomCopyNs = measureNanoTime {
                    val newId = roomDs.copyScenario(1L, "Copy 1")
                    assertTrue(newId != null && newId > 0)
                }
                csgStore.resetMetrics()
                val csgCopyNs = measureNanoTime {
                    val newId = csgStore.copyScenario(1L, copyId++, "Copy 1")
                    assertEquals(2L, newId)
                }
                val csgCopyMetrics = csgStore.metrics()

                // 6. Delete copy + orphan asset check
                val roomDelNs = measureNanoTime {
                    roomDs.deleteScenario(Identifier(databaseId = 2L)) { paths ->
                        roomDs.getReferencedImagePaths(paths)
                    }
                }
                csgStore.resetMetrics()
                val csgDelNs = measureNanoTime {
                    val orphaned = csgStore.deleteScenario(2L)
                    assertTrue(orphaned.isEmpty())
                }
                val csgDelMetrics = csgStore.metrics()

                fun row(op: String, rMs: Double, cMs: Double, note: String) {
                    val ratio = if (cMs > 0.0001) rMs / cMs else 0.0
                    sb.appendLine(
                        "| ${profile.label} | $op | ${"%.2f".format(rMs)} | ${"%.2f".format(cMs)} | **${"%.1f".format(ratio)}×** | $note |"
                    )
                }

                row("Overview (cold)", roomOverviewColdNs / 1e6, csgOverviewColdNs / 1e6, "${csgOverviewMetrics.sqlStatements} SQL, ${csgOverviewMetrics.bytesRead} B read")
                row("Overview (warm)", roomOverviewWarmMs, csgOverviewWarmMs, "summary_blob only")
                row("Full load + domain/index", roomLoadMs, csgLoadMs, "SoA + CSR, zero NULL cols")
                row("Lazy open + event[0]", roomLoadMs, csgLazyMs, "vs Room full load")
                row("Single edit + save", roomEditMs, csgEditMs, "${csgEditMetrics.sqlStatements / 3} SQL/edit, ${csgEditMetrics.bytesWritten / 3} B/edit")
                row("Copy scenario", roomCopyNs / 1e6, csgCopyNs / 1e6, "${csgCopyMetrics.sqlStatements} SQL vs 9-table clone")
                row("Delete + orphan check", roomDelNs / 1e6, csgDelNs / 1e6, "${csgDelMetrics.sqlStatements} SQL, O(1) ref counts")
                val sizeRatio = if (csgDiskBytes > 0) roomDiskBytes.toDouble() / csgDiskBytes else 0.0
                sb.appendLine(
                    "| ${profile.label} | On-disk DB size | ${roomDiskBytes / 1024} KiB | ${csgDiskBytes / 1024} KiB | **${"%.1f".format(sizeRatio)}× smaller** | raw CSG1 blob: ${csgBytes / 1024} KiB, ${compiled.strings.size} interned strings |"
                )
            } finally {
                roomDb.close()
                csgStore.close()
                tmpDir.deleteRecursively()
            }
        }
        println(sb.toString())
    }

    private fun dbFileSizeBytes(mainFile: File): Long {
        val wal = File(mainFile.parentFile, "${mainFile.name}-wal")
        val shm = File(mainFile.parentFile, "${mainFile.name}-shm")
        return (if (mainFile.exists()) mainFile.length() else 0L) +
            (if (wal.exists()) wal.length() else 0L) +
            (if (shm.exists()) shm.length() else 0L)
    }

    private fun io.github.vibhor1102.macrion.core.domain.model.event.Event.copyEvent(
        newActions: MutableList<io.github.vibhor1102.macrion.core.domain.model.action.Action>
    ): io.github.vibhor1102.macrion.core.domain.model.event.Event = when (this) {
        is io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent -> this.copy(actions = newActions)
        is io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent -> this.copy(actions = newActions)
    }
}
