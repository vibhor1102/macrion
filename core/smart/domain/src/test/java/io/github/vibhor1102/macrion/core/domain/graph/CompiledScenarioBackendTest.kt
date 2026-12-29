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
import io.github.vibhor1102.macrion.core.database.entity.CounterComparisonOperation
import io.github.vibhor1102.macrion.core.database.entity.CounterOperationValueType
import io.github.vibhor1102.macrion.core.database.entity.CountersEntity
import io.github.vibhor1102.macrion.core.database.entity.EventEntity
import io.github.vibhor1102.macrion.core.database.entity.EventToggleEntity
import io.github.vibhor1102.macrion.core.database.entity.EventToggleType
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.core.database.entity.NumberFormatType
import io.github.vibhor1102.macrion.core.database.entity.ScenarioEntity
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
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class CompiledScenarioBackendTest {

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun buildReactiveScenario(id: Long = 1L): CompleteScenario {
        val screen1 = CompleteEventEntity(
            event = EventEntity(10L, id, "Screen Start", 1, 0, true, EventType.IMAGE_EVENT, false, 100L, null),
            conditions = listOf(
                ConditionEntity(
                    id = 100L, eventId = 10L, name = "PlayBtn", type = ConditionType.ON_IMAGE_DETECTED,
                    priority = 0, shouldBeDetected = true, path = "assets/play.png",
                    areaLeft = 0, areaTop = 0, areaRight = 100, areaBottom = 100,
                    threshold = 5, detectionType = 1,
                    detectionAreaLeft = 0, detectionAreaTop = 0, detectionAreaRight = 1080, detectionAreaBottom = 2400,
                ),
                ConditionEntity(
                    id = 101L, eventId = 10L, name = "HpCheck", type = ConditionType.ON_NUMBER_DETECTED,
                    priority = 1, shouldBeDetected = true, threshold = 8,
                    detectionAreaLeft = 10, detectionAreaTop = 10, detectionAreaRight = 200, detectionAreaBottom = 50,
                    numberCounterComparisonOperation = CounterComparisonOperation.LOWER,
                    numberCounterOperationValueType = CounterOperationValueType.COUNTER,
                    numberCounterOperationCounterName = "hp_threshold",
                    numberFormatType = NumberFormatType.AUTO,
                ),
            ),
            actions = listOf(
                CompleteActionEntity(
                    ActionEntity(
                        id = 200L, eventId = 10L, priority = 0, name = "Tap Play", type = ActionType.CLICK,
                        clickPositionType = ClickPositionType.ON_DETECTED_CONDITION,
                        clickOnConditionId = 100L, pressDuration = 50L,
                    )
                ),
                CompleteActionEntity(
                    ActionEntity(
                        id = 201L, eventId = 10L, priority = 1, name = "Enable Trigger", type = ActionType.TOGGLE_EVENT,
                        toggleAll = false, toggleAllType = EventToggleType.ENABLE,
                    ),
                    eventsToggle = listOf(EventToggleEntity(300L, 201L, EventToggleType.ENABLE, 11L)),
                ),
            ),
        )
        val trigger1 = CompleteEventEntity(
            event = EventEntity(11L, id, "Trigger Watchdog", 1, -1, false, EventType.TRIGGER_EVENT, null, null, null),
            conditions = listOf(
                ConditionEntity(
                    id = 110L, eventId = 11L, name = "OnBcast", type = ConditionType.ON_BROADCAST_RECEIVED,
                    priority = 0, broadcastAction = "com.game.LEVEL_UP",
                ),
                ConditionEntity(
                    id = 111L, eventId = 11L, name = "OnTimer", type = ConditionType.ON_TIMER_REACHED,
                    priority = 0, timerValueMs = 3000L, restartWhenReached = true,
                ),
                ConditionEntity(
                    id = 112L, eventId = 11L, name = "OnCounter", type = ConditionType.ON_COUNTER_REACHED,
                    priority = 0, counterName = "hp_threshold",
                    counterComparisonOperation = CounterComparisonOperation.GREATER,
                    counterOperationValueType = CounterOperationValueType.NUMBER,
                    counterValue = 10.0,
                ),
            ),
            actions = emptyList(),
        )
        val unreachableScreen = CompleteEventEntity(
            event = EventEntity(12L, id, "Orphan Screen", 1, 1, false, EventType.IMAGE_EVENT, false, 0L, null),
            conditions = emptyList(),
            actions = emptyList(),
        )
        return CompleteScenario(
            scenario = ScenarioEntity(id = id, name = "Reactive Demo", detectionQuality = 700),
            events = listOf(screen1, trigger1, unreachableScreen),
            counters = listOf(CountersEntity("hp_threshold", id, 50.0)),
        )
    }

    @Test
    fun backendImportEditStartExportAndRollbackMaintainCleanIsolation() = runTest {
        val roomDb = Room.inMemoryDatabaseBuilder(context(), ClickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        CompiledScenarioStore(context(), databaseName = null).use { csgStore ->
            try {
                // Seed authoritative Room database
                val orig = ClickDatabaseBridge.compileFromCompleteScenario(buildReactiveScenario(1L))
                ClickDatabaseBridge.exportToClickDatabase(roomDb, orig, assignNewScenarioId = false)

                val backend = CompiledScenarioBackend(roomDb, csgStore)
                val imported = requireNotNull(backend.importScenarioFromRoom(1L, verifyRoundTrip = true))
                assertTrue(imported.verifiedRoundTrip)
                assertEquals(3, imported.eventCount)

                // Open lazy editor session without decoding graph upfront
                val session = requireNotNull(backend.openEditorSession(1L))
                assertFalse(session.isMaterialized)
                assertEquals("Reactive Demo", session.summary.name)

                // Discard test leaves store untouched
                session.stage(ScenarioDelta.UpdateActionName(200L, "Discarded Name"))
                session.discard()
                assertEquals(0, session.pendingEditCount)

                // Commit incremental edit atomically in CSG only (NO dual-write to Room!)
                session.stage(ScenarioDelta.UpdateActionName(200L, "Edited In CSG"))
                session.commit()

                // Verify Room is completely untouched until explicit export
                val roomBeforeExport = roomDb.scenarioDao().getCompleteScenario(1L)!!
                assertEquals("Tap Play", roomBeforeExport.events.first().actions.first().action.name)

                // Direct compiled runtime plan sees the CSG edit immediately
                val plan = requireNotNull(backend.openRuntimePlan(1L))
                assertEquals("Edited In CSG", plan.actionEntityAt(0).action.name)

                // Explicit export commits back into Room
                backend.exportScenarioToRoom(1L)
                val roomAfterExport = roomDb.scenarioDao().getCompleteScenario(1L)!!
                assertEquals("Edited In CSG", roomAfterExport.events.first().actions.first().action.name)

                // Rollback removes CSG copy while leaving authoritative Room intact
                backend.rollbackScenarioToRoom(1L)
                assertNull(backend.openRuntimePlan(1L))
                assertNotNull(roomDb.scenarioDao().getCompleteScenario(1L))
            } finally {
                roomDb.close()
            }
        }
    }

    @Test
    fun compiledRuntimePlanProducesAccurateReactiveDescriptorFor120And130() {
        val snap = ClickDatabaseBridge.compileFromCompleteScenario(buildReactiveScenario(1L))
        val plan = CompiledRuntimePlan.fromSnapshot(snap)
        val rx = plan.reactive

        assertEquals(2, rx.screenCount)
        assertEquals(1, rx.triggerCount)
        assertEquals(1, rx.counterCount)
        assertEquals(1, rx.broadcastCount)
        assertTrue(rx.hasAnyTimers)
        assertTrue(rx.hasAnyBroadcasts)
        assertTrue(rx.hasAnyCounters)

        assertTrue(rx.triggerHasCounter[0])
        assertTrue(rx.triggerHasBroadcast[0])
        assertTrue(rx.triggerHasTimer[0])
        assertTrue(rx.triggerCanSelfRepeat[0])
        assertTrue(rx.screenHasCounterOperand[0])
        assertFalse(rx.screenHasCounterOperand[1])

        // Reachability: screen 0 (enabled) -> trigger 0 (toggled by screen 0); screen 1 is unreachable
        assertTrue(plan.isScreenReachable(0))
        assertTrue(plan.isTriggerReachable(0))
        assertFalse(plan.isScreenReachable(1))
        assertEquals(listOf(0), rx.counterToTriggerSlots[0].toList())
        assertEquals(listOf(0), rx.counterToNumberScreenSlots[0].toList())
        assertEquals(listOf(0), rx.broadcastToTriggerSlots[0].toList())
        assertEquals(0, rx.timerConditionDbIdToTriggerSlot[111L])
    }

    @Test
    fun assetReconciliationAndHealthCheckRepairDriftedReferences() {
        CompiledScenarioStore(context(), databaseName = null).use { store ->
            store.putSnapshot(ClickDatabaseBridge.compileFromCompleteScenario(buildReactiveScenario(1L)))
            assertEquals(1, store.getAssetRefCount("assets/play.png"))

            // Inject drift: wrong ref count + phantom stale asset
            store.corruptAssetRefForTest("assets/play.png", 99)
            store.corruptAssetRefForTest("assets/phantom.png", 5)

            val beforeHealth = store.healthCheck()
            assertTrue(beforeHealth.sqliteIntegrityOk)
            assertEquals(2, beforeHealth.driftedAssetRefCount)

            val report = store.reconcileAssetRefs()
            assertEquals(1, report.scenariosScanned)
            assertEquals(1, report.expectedUniqueAssets)
            assertEquals(1, report.repairedEntries)
            assertEquals(1, report.removedStaleEntries)

            assertEquals(1, store.getAssetRefCount("assets/play.png"))
            assertEquals(0, store.getAssetRefCount("assets/phantom.png"))
            assertEquals(0, store.healthCheck().driftedAssetRefCount)
        }
    }

    @Test
    fun repeated200EditsThroughMultipleCompactionCyclesRemainLosslessAndBounded() {
        val file = File(context().cacheDir, "csg_compaction_${System.nanoTime()}.db")
        try {
            CompiledScenarioStore(
                context(),
                databaseName = file.absolutePath,
                compactionDeltaThreshold = 32,
                synchronousMode = "FULL",
            ).use { store ->
                store.putSnapshot(ClickDatabaseBridge.compileFromCompleteScenario(buildReactiveScenario(1L)))
                repeat(200) { i ->
                    store.appendDelta(1L, ScenarioDelta.UpdateActionName(200L, "Edit #$i"))
                }
                assertTrue("Expected >= 6 compactions", store.metrics().compactions >= 6L)
                assertTrue("Pending deltas should stay bounded", store.pendingDeltaCount(1L) < 32)
            }

            // Reopen cold with FULL sync durability verification
            CompiledScenarioStore(
                context(),
                databaseName = file.absolutePath,
                synchronousMode = "FULL",
            ).use { reopened ->
                val loaded = requireNotNull(reopened.loadSnapshot(1L))
                assertEquals(201L, loaded.version)
                assertEquals("Edit #199", ClickDatabaseBridge.materializeAction(loaded, 0).action.name)
                val health = reopened.healthCheck()
                assertTrue(health.sqliteIntegrityOk)
                assertTrue(health.corruptBaseScenarios.isEmpty())
                assertTrue(health.scenariosWithCorruptDeltas.isEmpty())
                assertEquals(0, health.driftedAssetRefCount)
            }
        } finally {
            file.delete()
            File(file.parentFile, "${file.name}-wal").delete()
            File(file.parentFile, "${file.name}-shm").delete()
        }
    }

    @Test
    fun concurrentReadsAndDeltaWritesWithCompactionAreLinearizableAndCrashFree() {
        val file = File(context().cacheDir, "csg_concurrent_${System.nanoTime()}.db")
        val pool = Executors.newFixedThreadPool(4)
        try {
            CompiledScenarioStore(
                context(),
                databaseName = file.absolutePath,
                compactionDeltaThreshold = 16,
            ).use { store ->
                store.putSnapshot(ClickDatabaseBridge.compileFromCompleteScenario(buildReactiveScenario(1L)))
                val error = AtomicReference<Throwable?>(null)
                val readsCompleted = AtomicInteger(0)
                val startLatch = CountDownLatch(1)
                val doneLatch = CountDownLatch(4)

                // 1 writer doing 60 edits across ~3 compactions
                pool.submit {
                    try {
                        startLatch.await()
                        repeat(60) { i ->
                            store.appendDelta(1L, ScenarioDelta.UpdateActionName(200L, "W-$i"))
                        }
                    } catch (t: Throwable) {
                        error.compareAndSet(null, t)
                    } finally {
                        doneLatch.countDown()
                    }
                }

                // 3 concurrent readers reading full snapshots + runtime plans
                repeat(3) {
                    pool.submit {
                        try {
                            startLatch.await()
                            repeat(40) {
                                val snap = requireNotNull(store.loadSnapshot(1L))
                                val plan = CompiledRuntimePlan.fromSnapshot(snap)
                                assertEquals(2, plan.reactive.screenCount)
                                assertEquals(1, plan.reactive.triggerCount)
                                readsCompleted.incrementAndGet()
                            }
                        } catch (t: Throwable) {
                            error.compareAndSet(null, t)
                        } finally {
                            doneLatch.countDown()
                        }
                    }
                }

                startLatch.countDown()
                doneLatch.await()
                assertNull("Unexpected concurrent error: ${error.get()}", error.get())
                assertEquals(120, readsCompleted.get())

                val finalSnap = requireNotNull(store.loadSnapshot(1L))
                assertEquals("W-59", ClickDatabaseBridge.materializeAction(finalSnap, 0).action.name)
            }
        } finally {
            pool.shutdownNow()
            file.delete()
            File(file.parentFile, "${file.name}-wal").delete()
            File(file.parentFile, "${file.name}-shm").delete()
        }
    }
}
