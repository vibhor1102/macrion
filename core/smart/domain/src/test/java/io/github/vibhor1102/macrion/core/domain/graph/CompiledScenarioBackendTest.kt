/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import androidx.room.Room
import androidx.room.withTransaction
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import io.github.vibhor1102.macrion.core.database.entity.ScenarioFolderEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioStatsEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.junit.Rule
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class CompiledScenarioBackendTest {

    @get:Rule val temporary = TemporaryFolder()

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun buildReactiveScenario(id: Long = 1L, imagePath: String = "assets/play.png"): CompleteScenario {
        val screen1 = CompleteEventEntity(
            event = EventEntity(10L, id, "Screen Start", 1, 0, true, EventType.IMAGE_EVENT, false, 100L, null),
            conditions = listOf(
                ConditionEntity(
                    id = 100L, eventId = 10L, name = "PlayBtn", type = ConditionType.ON_IMAGE_DETECTED,
                    priority = 0, shouldBeDetected = true, path = imagePath,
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
            actions = listOf(CompleteActionEntity(ActionEntity(202, 11, name = "Wait", type = ActionType.PAUSE, pauseDuration = 50))),
        )
        val unreachableScreen = CompleteEventEntity(
            event = EventEntity(12L, id, "Orphan Screen", 1, 1, false, EventType.IMAGE_EVENT, false, 0L, null),
            conditions = listOf(ConditionEntity(120, 12, "Color", ConditionType.ON_COLOR_DETECTED,
                priority = 0, shouldBeDetected = true, threshold = 1, colorRgba = 0,
                detectionAreaLeft = 0, detectionAreaTop = 0, detectionAreaRight = 5, detectionAreaBottom = 5)),
            actions = listOf(CompleteActionEntity(ActionEntity(203, 12, name = "Wait", type = ActionType.PAUSE, pauseDuration = 50))),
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
                val image = roomImage(1)
                val orig = ClickDatabaseBridge.compileFromCompleteScenario(buildReactiveScenario(1L, image.name))
                ClickDatabaseBridge.exportToClickDatabase(roomDb, orig, assignNewScenarioId = false)

                val backend = backend(roomDb, csgStore)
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
                assertEquals("Edited In CSG", session.event(0).actions.first().action.name)
                session.commit()
                assertEquals("Edited In CSG", session.event(0).actions.first().action.name)

                // Verify Room is completely untouched until explicit export
                val roomBeforeExport = roomDb.scenarioDao().getCompleteScenario(1L)!!
                assertEquals("Tap Play", roomBeforeExport.events.first().actions.first().action.name)

                // Direct compiled runtime plan sees the CSG edit immediately
                assertEquals("Edited In CSG", backend.withRuntimePlan(1L) { plan, _ -> plan.actionEntityAt(0).action.name })

                // Explicit export commits back into Room
                backend.exportScenarioToRoom(1L)
                val roomAfterExport = roomDb.scenarioDao().getCompleteScenario(1L)!!
                assertEquals("Edited In CSG", roomAfterExport.events.first().actions.first().action.name)

                // Rollback removes CSG copy while leaving authoritative Room intact
                backend.rollbackScenarioToRoom(1L)
                assertNull(backend.withRuntimePlan(1L) { _, _ -> true })
                assertNotNull(roomDb.scenarioDao().getCompleteScenario(1L))
                assertTrue(image.isFile)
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
                assertEquals(2, store.writerSynchronousModeForTest())
                var revision = store.openLazy(1L)!!.revision
                repeat(200) { i ->
                    revision = store.appendDelta(1L, ScenarioDelta.UpdateActionName(200L, "Edit #$i"), revision).revision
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
                        var revision = store.openLazy(1L)!!.revision
                        repeat(60) { i ->
                            revision = store.appendDelta(1L, ScenarioDelta.UpdateActionName(200L, "W-$i"), revision).revision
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

    @Test
    fun staleSessionsAcrossStoreHandlesCannotOverwriteNewerOrRecreatedGraphs() {
        val path = temporary.newFile().absolutePath
        CompiledScenarioStore(context(), path).use { store ->
            CompiledScenarioStore(context(), path).use { other ->
                seed(store)
                val stale = editor(store)
                val notReadYet = store.openLazy(1L)!!
                val newer = editor(other)
                val original = stale.event(0).event

                newer.stage(ScenarioDelta.UpdateEventMeta(10, "New", 1, 0, false, false, 100, null))
                newer.commit()
                stale.stage(ScenarioDelta.UpdateEventMeta(10, "Stale", 1, 0, original.enabledOnStart, false, 100, null))
                assertThrows(CsgEditConflictException::class.java) { stale.commit() }
                assertEquals(1, stale.pendingEditCount)
                assertThrows(CsgEditConflictException::class.java) { notReadYet.snapshot() }
                assertFalse(editor(store).event(0).event.enabledOnStart)
                assertEquals("New", store.listOverviews().single().firstScreenEventName)

                assertTrue(other.deleteScenario(1L))
                seed(other)
                newer.stage(ScenarioDelta.RemoveEvent(10))
                assertThrows(CsgEditConflictException::class.java) { newer.commit() }
                assertEquals("Screen Start", editor(store).event(0).event.name)
            }
        }
    }

    @Test
    fun readSpanningCompactionCannotLoseAnEarlierCommittedRename() {
        val path = temporary.newFile().absolutePath
        CompiledScenarioStore(context(), path, compactionByteRatio = 100.0).use { store ->
            seed(store)
            store.appendDelta(1L, ScenarioDelta.UpdateActionName(200L, "Already saved"), store.openLazy(1L)!!.revision)
            val baseRead = CountDownLatch(1)
            val finishRead = CountDownLatch(1)
            val writerStarted = CountDownLatch(1)
            val threads = Executors.newFixedThreadPool(2)
            try {
                store.afterBaseReadForTest = {
                    baseRead.countDown()
                    check(finishRead.await(10, TimeUnit.SECONDS))
                }
                val read = threads.submit<CompiledScenarioSnapshot> { store.loadSnapshot(1L)!! }
                assertTrue(baseRead.await(10, TimeUnit.SECONDS))
                store.afterBaseReadForTest = null
                val compact = threads.submit<CompiledScenarioSnapshot> {
                    writerStarted.countDown()
                    store.compact(1L)!!
                }
                assertTrue(writerStarted.await(10, TimeUnit.SECONDS))
                // On this API the read holds the SQLite transaction until both parts are read.
                assertThrows(java.util.concurrent.TimeoutException::class.java) { compact.get(150, TimeUnit.MILLISECONDS) }
                finishRead.countDown()
                assertEquals("Already saved", actionName(read.get(10, TimeUnit.SECONDS)))
                assertEquals("Already saved", actionName(compact.get(10, TimeUnit.SECONDS)))
            } finally {
                finishRead.countDown()
                threads.shutdownNow()
            }
        }
    }

    @Test
    fun invalidSecondOperationAndInjectedCommitFailureLeaveNoPartialState() {
        val path = temporary.newFile().absolutePath
        CompiledScenarioStore(context(), path).use { store ->
            seed(store)
            val revision = store.openLazy(1L)!!.revision
            assertThrows(IllegalArgumentException::class.java) {
                store.appendDeltasBatch(1L, listOf(ScenarioDelta.RemoveCondition(100), ScenarioDelta.RemoveEvent(9999)), revision)
            }
            store.beforeAppendCommitForTest = { throw IllegalStateException("injected after writes") }
            try {
                assertThrows(IllegalStateException::class.java) {
                    store.appendDeltasBatch(1L, listOf(ScenarioDelta.RemoveCondition(100), ScenarioDelta.RemoveAction(200), ScenarioDelta.RecordUsage(1)), revision)
                }
            } finally {
                store.beforeAppendCommitForTest = null
            }
            assertEquals(revision, store.openLazy(1L)!!.revision)
            assertEquals(0, store.pendingDeltaCount(1L))
            assertEquals(1, store.getAssetRefCount("assets/play.png"))
            assertEquals(0L, store.listOverviews().single().startCount)
        }
        CompiledScenarioStore(context(), path).use { reopened ->
            assertEquals(6, reopened.loadSnapshot(1L)!!.conditions.size)
            assertEquals("Tap Play", actionName(reopened.loadSnapshot(1L)!!))
        }
    }

    @Test
    fun recoveryDiscardsDamagedBatchAndSuffixAndRestoresSummaryAndAssetOwnership() {
        val path = temporary.newFile().absolutePath
        CompiledScenarioStore(context(), path, compactionByteRatio = 100.0).use { store ->
            seed(store)
            assertEquals(2L, store.copyScenario(1L, 2L, "Shared copy"))
            val draft = editor(store)
            draft.stage(ScenarioDelta.UpdateActionName(200L, "Keep this"))
            draft.commit()
            draft.stage(ScenarioDelta.UpdateScenarioMeta("Discard this", 500, 0.0, false, false, emptyList()))
            draft.stage(ScenarioDelta.RemoveCondition(100))
            draft.stage(ScenarioDelta.RemoveAction(200))
            draft.commit()
            draft.stage(ScenarioDelta.RecordUsage(99))
            draft.commit()
            val preRecoveryVersion = draft.summary.version
            assertEquals(1, store.getAssetRefCount("assets/play.png"))
            assertEquals("Discard this", store.openLazy(1L)!!.summary.name)
            writeRaw(path, "UPDATE csg_delta SET crc32 = crc32 + 1 WHERE scenario_id = 1 AND seq = 2")
            assertThrows(CsgCorruptException::class.java) { store.loadSnapshot(1L) }

            val recovery = store.recoverScenario(1L)
            assertEquals(1, recovery.validBatchesRetained)
            assertEquals(2L, recovery.discardedOrMissingBatches)
            val recovered = store.loadSnapshot(1L)!!
            assertTrue(recovered.version > preRecoveryVersion)
            assertEquals("Keep this", actionName(recovered))
            assertEquals("Reactive Demo", recovered.name)
            assertEquals(0L, recovered.startCount)
            assertEquals(recovered.buildSummaryHeader(), store.openLazy(1L)!!.summary)
            assertEquals(2, store.getAssetRefCount("assets/play.png"))
            assertTrue(store.deleteScenario(2L))
            assertEquals(1, store.getAssetRefCount("assets/play.png"))
            draft.stage(ScenarioDelta.RecordUsage(100))
            assertThrows(CsgEditConflictException::class.java) { draft.commit() }
        }
    }

    @Test
    fun copiedGraphRejectsCollisionAndAValidBatchFromAnotherScenario() {
        val path = temporary.newFile().absolutePath
        CompiledScenarioStore(context(), path, compactionByteRatio = 100.0).use { store ->
            seed(store)
            assertThrows(IllegalArgumentException::class.java) { store.copyScenario(1, 2, " ") }
            assertEquals(2L, store.copyScenario(1, 2, "Copy"))
            val source = editor(store)
            val copy = editor(store, 2)
            source.stage(ScenarioDelta.UpdateActionName(200L, "Source rename"))
            source.commit()
            copy.stage(ScenarioDelta.UpdateActionName(200L, "Copied rename"))
            copy.commit()
            assertNull(store.copyScenario(1, 2, "Collision"))
            assertEquals("Copied rename", actionName(store.loadSnapshot(2)!!))
            assertEquals(2, store.getAssetRefCount("assets/play.png"))
            writeRaw(path, """
                UPDATE csg_delta SET payload = (SELECT payload FROM csg_delta WHERE scenario_id = 1),
                    crc32 = (SELECT crc32 FROM csg_delta WHERE scenario_id = 1)
                WHERE scenario_id = 2
            """.trimIndent())
            assertEquals("Source rename", actionName(store.loadSnapshot(1)!!))
            assertThrows(CsgCorruptException::class.java) { store.loadSnapshot(2) }
        }
    }

    @Test
    fun missingFinalBatchIsDetectedAndRecoveryDoesNotInventItsEffects() {
        val path = temporary.newFile().absolutePath
        CompiledScenarioStore(context(), path, compactionByteRatio = 100.0).use { store ->
            seed(store)
            val draft = editor(store)
            draft.stage(ScenarioDelta.UpdateActionName(200L, "Keep"))
            draft.commit()
            draft.stage(ScenarioDelta.RecordUsage(23))
            draft.commit()
            writeRaw(path, "DELETE FROM csg_delta WHERE scenario_id = 1 AND seq = 2")
            assertThrows(CsgCorruptException::class.java) { store.loadSnapshot(1L) }
            assertEquals(1L, store.recoverScenario(1L).discardedOrMissingBatches)
            assertEquals("Keep", actionName(store.loadSnapshot(1L)!!))
            assertEquals(0L, store.openLazy(1L)!!.summary.startCount)
        }
    }

    @Test
    fun inPlaceExportPreservesChildIdsUpdatesUsageAndRejectsNewerRoomGraph() = runTest {
        val room = openRoom()
        CompiledScenarioStore(context(), databaseName = null).use { store ->
            room.useRoom {
                val path = roomImage(2).name
                val input = ClickDatabaseBridge.compileFromCompleteScenario(
                    buildReactiveScenario(imagePath = path), ScenarioStatsEntity(0, 1, 10, 7),
                )
                ClickDatabaseBridge.exportToClickDatabase(room, input)
                val backend = backend(room, store)
                backend.importScenarioFromRoom(1)!!
                backend.withRuntimePlan(1) { _, run -> backend.recordUsage(1, run, 20) }
                val session = backend.openEditorSession(1)!!
                session.stage(ScenarioDelta.UpdateActionName(200, "From sidecar"))
                session.commit()
                assertEquals(1L, backend.exportScenarioToRoom(1))
                assertEquals(1L, backend.exportScenarioToRoom(1))
                assertEquals(8L, room.scenarioDao().getScenarioStats(1).single().startCount)
                assertEquals(20L, room.scenarioDao().getScenarioStats(1).single().lastStartTimestampMs)
                val old = room.scenarioDao().getCompleteScenario(1)!!
                assertEquals("From sidecar", old.events.first().actions.first().action.name)
                assertEquals(200L, old.events.first().actions.first().action.id)
                assertEquals(path, old.events.first().conditions.first().path)

                room.scenarioDao().update(old.scenario.copy(name = "Room edited later"))
                session.stage(ScenarioDelta.UpdateActionName(200, "Conflicting sidecar"))
                session.commit()
                val error = runCatching { backend.exportScenarioToRoom(1) }.exceptionOrNull()
                assertTrue(error is CsgEditConflictException)
                assertEquals("Room edited later", room.scenarioDao().getCompleteScenario(1)!!.scenario.name)
                assertEquals(8L, room.scenarioDao().getScenarioStats(1).single().startCount)
            }
        }
    }

    @Test
    fun exportAsNewRemapsChildrenAndAssetsAndSurvivesRoomOriginalCleanup() = runTest {
        val room = openRoom()
        CompiledScenarioStore(context(), databaseName = null).use { store ->
            room.useRoom {
                val file = roomImage(3)
                val bytes = file.readBytes()
                ClickDatabaseBridge.exportToClickDatabase(room, ClickDatabaseBridge.compileFromCompleteScenario(buildReactiveScenario(imagePath = file.name)))
                val backend = backend(room, store)
                backend.importScenarioFromRoom(1)!!
                assertEquals(10L, backend.copyScenario(1, 10, "Copy"))
                val source = room.scenarioDao().getCompleteScenario(1)!!
                val mirror = store.loadSnapshot(10)!!.uniqueImagePaths().single()
                assertNotEquals(file.name, mirror)
                assertTrue(runCatching { backend.exportScenarioToRoom(10) }.exceptionOrNull() is CsgEditConflictException)
                val exportedId = backend.exportScenarioToRoom(10, assignNewScenarioId = true)!!
                val copied = room.scenarioDao().getCompleteScenario(exportedId)!!
                val copiedCondition = copied.events.first().conditions.first()
                val copiedClick = copied.events.first().actions.first().action
                val copiedToggle = copied.events.first().actions.flatMap { it.eventsToggle }.single()
                assertNotEquals(source.events.first().event.id, copied.events.first().event.id)
                assertNotEquals(100L, copiedCondition.id)
                assertNotEquals(200L, copiedClick.id)
                assertEquals(copiedCondition.id, copiedClick.clickOnConditionId)
                assertTrue(copied.events.any { it.event.id == copiedToggle.toggleEventId })
                assertNotEquals(file.name, copiedCondition.path)
                assertNotEquals(mirror, copiedCondition.path)

                room.scenarioDao().delete(1)
                assertTrue(file.delete()) // simulate Room cleanup of its original
                assertTrue(File(context().filesDir, mirror).readBytes().contentEquals(bytes))
                assertTrue(File(context().filesDir, copiedCondition.path!!).readBytes().contentEquals(bytes))
                assertTrue(backend.rollbackScenarioToRoom(10))
                assertTrue(File(context().filesDir, copiedCondition.path!!).isFile)
            }
        }
    }

    @Test
    fun insertWithCollidingChildRollsBackEntireRoomScenario() = runTest {
        openRoom().useRoom { room ->
            val graph = ClickDatabaseBridge.compileFromCompleteScenario(buildReactiveScenario())
            ClickDatabaseBridge.exportToClickDatabase(room, graph)
            val collision = graph.withMetadata(newScenarioId = 2L)
            val failure = runCatching { ClickDatabaseBridge.exportToClickDatabase(room, collision) }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertNull(room.scenarioDao().getCompleteScenario(2L))
            assertEquals("Tap Play", room.scenarioDao().getCompleteScenario(1L)!!.events.first().actions.first().action.name)
        }
    }

    @Test
    fun inPlaceExportDoesNotCascadeIntoAnotherRoomScenario() = runTest {
        openRoom().useRoom { room ->
            CompiledScenarioStore(context(), databaseName = null).use { store ->
                val complete = buildReactiveScenario(imagePath = roomImage(6).name)
                ClickDatabaseBridge.exportToClickDatabase(room, ClickDatabaseBridge.compileFromCompleteScenario(complete))
                room.scenarioDao().add(ScenarioEntity(2, "Other scenario", 700))
                room.eventDao().addEvents(listOf(EventEntity(2000, 2, "Other event", 1, 0, true, EventType.TRIGGER_EVENT)))
                room.actionDao().addActions(listOf(ActionEntity(3000, 2000, name = "External toggle", type = ActionType.TOGGLE_EVENT)))
                room.actionDao().addEventToggles(listOf(EventToggleEntity(4000, 3000, EventToggleType.ENABLE, 12)))
                val backend = backend(room, store)
                backend.importScenarioFromRoom(1)!!
                val editor = backend.openEditorSession(1)!!
                editor.stage(ScenarioDelta.RemoveEvent(12))
                editor.commit()
                assertTrue(runCatching { backend.exportScenarioToRoom(1) }.exceptionOrNull() is CsgEditConflictException)
                assertTrue(room.eventDao().getEvents(1).any { it.id == 12L })
                assertEquals(12L, room.actionDao().getEventsToggles(3000).single().toggleEventId)
            }
        }
    }

    @Test
    fun disableOnlyEdgesCannotMakeDisabledEventsReachable() {
        val scenario = buildReactiveScenario()
        val first = scenario.events.first()
        val disabledAll = first.actions.map {
            if (it.action.type != ActionType.TOGGLE_EVENT) it else it.copy(
                action = it.action.copy(toggleAll = true, toggleAllType = EventToggleType.DISABLE),
                eventsToggle = emptyList(),
            )
        }
        val changed = scenario.copy(events = listOf(first.copy(actions = disabledAll)) + scenario.events.drop(1))
        val plan = CompiledRuntimePlan.fromSnapshot(ClickDatabaseBridge.compileFromCompleteScenario(changed))
        assertFalse(plan.isTriggerReachable(0))
    }

    @Test
    fun runtimeRangesUseExecutionPriorityEvenWhenRelationsArriveInReverseOrder() {
        val scenario = buildReactiveScenario()
        val first = scenario.events.first()
        val reversed = first.copy(actions = first.actions.reversed(), conditions = first.conditions.reversed())
        val graph = ClickDatabaseBridge.compileFromCompleteScenario(scenario.copy(events = listOf(reversed) + scenario.events.drop(1)))
        val plan = CompiledRuntimePlan.fromSnapshot(graph)
        val actionSlots = plan.screenActionRange(0)
        assertEquals(listOf(200L, 201L), actionSlots.map { plan.actionEntityAt(it).action.id })
        assertEquals(listOf(100L, 101L), plan.screenConditionRange(0).map { plan.conditionEntityAt(it).id })
        assertEquals(listOf(1), plan.toggleTargetEventIndices(actionSlots.last).toList())
    }

    @Test
    fun removingAnEarlierScreenEventRebasesFolderPositionAndOverview() {
        val scenario = buildReactiveScenario().let { it.copy(scenario = it.scenario.copy(folders = listOf(ScenarioFolderEntity("Later", 1)))) }
        CompiledScenarioStore(context(), databaseName = null).use { store ->
            store.putSnapshot(ClickDatabaseBridge.compileFromCompleteScenario(scenario))
            val draft = editor(store)
            draft.stage(ScenarioDelta.RemoveEvent(10L))
            draft.commit()
            val current = store.loadSnapshot(1L)!!
            assertEquals(0, current.folders.eventIndices.single())
            assertEquals(current.buildSummaryHeader(), draft.summary)
        }
    }

    @Test
    fun v1MigrationKeepsEditsAndIsolatesImagesBeforePublishing() {
        val db = temporary.newFile()
        val image = roomImage(4)
        val expectedBytes = image.readBytes()
        createLegacyStore(db, image.name, damaged = false)
        CompiledScenarioStore(context(), db.absolutePath).use { store ->
            val snapshot = store.loadSnapshot(1)!!
            assertEquals("Legacy pending edit", actionName(snapshot))
            assertEquals(0, store.pendingDeltaCount(1))
            val path = snapshot.uniqueImagePaths().single()
            assertNotEquals(image.name, path)
            assertTrue(image.delete())
            assertTrue(File(context().filesDir, path).readBytes().contentEquals(expectedBytes))
            assertEquals(1, store.getAssetRefCount(path))
        }
    }

    @Test
    fun failedV1MigrationLeavesTheOldGraphAndJournalAvailable() {
        val db = temporary.newFile()
        createLegacyStore(db, roomImage(5).name, damaged = true)
        CompiledScenarioStore(context(), db.absolutePath).use { store ->
            assertThrows(CsgCorruptException::class.java) { store.loadSnapshot(1) }
        }
        SQLiteDatabase.openDatabase(db.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { legacy ->
            assertEquals(1, legacy.version)
            legacy.rawQuery("SELECT (SELECT COUNT(*) FROM csg_scenario), (SELECT COUNT(*) FROM csg_delta)", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(1, it.getInt(0))
                assertEquals(1, it.getInt(1))
            }
        }
    }

    private fun createLegacyStore(file: File, imagePath: String, damaged: Boolean) {
        val graph = ClickDatabaseBridge.compileFromCompleteScenario(buildReactiveScenario(imagePath = imagePath)).encode()
        val edit = ScenarioDelta.UpdateActionName(200L, "Legacy pending edit").encode()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE csg_scenario (id INTEGER PRIMARY KEY, version INTEGER, snapshot_blob BLOB, content_crc32 INTEGER)")
            db.execSQL("CREATE TABLE csg_delta (scenario_id INTEGER, seq INTEGER, base_version INTEGER, crc32 INTEGER, payload BLOB)")
            db.execSQL("CREATE TABLE csg_asset_ref (path TEXT PRIMARY KEY, ref_count INTEGER)")
            db.execSQL("INSERT INTO csg_scenario VALUES (1, 1, ?, ?)", arrayOf(graph, computeCrc32(graph)))
            db.execSQL("INSERT INTO csg_delta VALUES (1, 1, 1, ?, ?)", arrayOf(computeCrc32(edit) + if (damaged) 1 else 0, edit))
            db.version = 1
        }
    }

    private val coordinator = ConditionImageWrites()

    private fun backend(room: ClickDatabase, store: CompiledScenarioStore) =
        CompiledScenarioBackend(room, store, coordinator) { paths ->
            paths.forEach { File(context().filesDir, it).delete() }
        }

    private suspend fun seedRoom(room: ClickDatabase, image: File) {
        val snapshot = ClickDatabaseBridge.compileFromCompleteScenario(
            buildReactiveScenario(imagePath = image.name), ScenarioStatsEntity(0, 1, 10, 7),
        )
        ClickDatabaseBridge.exportToClickDatabase(room, snapshot)
    }

    private fun seed(store: CompiledScenarioStore) {
        store.putSnapshot(ClickDatabaseBridge.compileFromCompleteScenario(buildReactiveScenario()))
    }

    private fun editor(store: CompiledScenarioStore, id: Long = 1L) =
        EditorGraphSession(id, store, store.openLazy(id)!!) {}

    private fun actionName(snapshot: CompiledScenarioSnapshot): String =
        ClickDatabaseBridge.materializeAction(snapshot, snapshot.actions.findByDbId(200L)).action.name

    private fun openRoom(): ClickDatabase = Room.inMemoryDatabaseBuilder(context(), ClickDatabase::class.java)
        .allowMainThreadQueries().build()

    private fun roomImage(id: Int): File = File(context().filesDir, "Condition_$id.png").apply {
        writeBytes(byteArrayOf(1, 2, id.toByte(), 4))
    }

    private fun writeRaw(path: String, sql: String) {
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { it.execSQL(sql) }
    }

    @Test
    fun warmAppendRejectsPersistedDamageEvenWhenItWouldCompact() {
        for (threshold in listOf(2, 64)) for (damage in listOf(
            "DELETE FROM csg_delta WHERE seq=1",
            "UPDATE csg_delta SET crc32=crc32+1 WHERE seq=1",
            "UPDATE csg_base SET content_crc32=content_crc32+1",
        )) {
            val path = temporary.newFile().absolutePath
            CompiledScenarioStore(context(), path, threshold, 100.0).use { store ->
                seed(store)
                val session = editor(store)
                session.stage(ScenarioDelta.UpdateActionName(200, "First"))
                session.commit()
                val revision = session.revision
                writeRaw(path, damage)
                session.stage(ScenarioDelta.UpdateActionName(200, "Must fail"))
                assertThrows(CsgCorruptException::class.java) { session.commit() }
                assertEquals(revision, store.openLazy(1)!!.revision)
                assertEquals(1, session.pendingEditCount)
                assertEquals(0L, store.metrics().compactions)
            }
        }
    }

    @Test
    fun untrustedHeadCannotAuthorizeRollbackOrDestroyAnIntactPrefix() {
        for (assignment in listOf("head_seq=1", "head_revision=0", "incarnation='other'", "room_anchor='other'",
            "journal_bytes=1", "export_token='other'", "graph_version=1")) {
            val path = temporary.newFile().absolutePath
            CompiledScenarioStore(context(), path, compactionByteRatio = 100.0).use { store ->
                seed(store)
                val session = editor(store)
                repeat(3) {
                    session.stage(ScenarioDelta.UpdateActionName(200, "Edit $it"))
                    session.commit()
                }
                writeRaw(path, "UPDATE csg_scenario SET $assignment")
                assertThrows(CsgCorruptException::class.java) { store.recoverScenario(1) }
                assertThrows(CsgCorruptException::class.java) { store.listOverviews() }
                assertThrows(CsgCorruptException::class.java) { store.deleteScenario(1) }
                assertEquals(3, store.pendingDeltaCount(1))
            }
        }
    }

    @Test
    fun recoveryCannotPropagateLossToAnAlreadyExportedRoomGraph() = runTest {
        val path = temporary.newFile().absolutePath
        openRoom().useRoom { room ->
            seedRoom(room, roomImage(20))
            CompiledScenarioStore(context(), path, compactionByteRatio = 100.0).use { store ->
                val gateway = backend(room, store)
                gateway.importScenarioFromRoom(1)
                val session = gateway.openEditorSession(1)!!
                session.stage(ScenarioDelta.UpdateActionName(200, "Keep in Room"))
                session.stage(ScenarioDelta.RecordUsage(20))
                session.commit()
                gateway.exportScenarioToRoom(1)
                writeRaw(path, "DELETE FROM csg_delta")
                assertEquals(1L, store.recoverScenario(1).discardedOrMissingBatches)
                assertEquals(7L, store.loadSnapshot(1)!!.startCount)
                assertTrue(runCatching { gateway.exportScenarioToRoom(1) }.exceptionOrNull() is CsgEditConflictException)
                val intact = room.withTransaction { room.readRoomScenario(1)!! }
                assertEquals(8L, intact.stats!!.startCount)
                assertEquals("Keep in Room", intact.complete.events.first().actions.first().action.name)
            }
        }
    }

    @Test
    fun anActivePublisherExcludesCompetingHandlesAndNestedRoomTransactions() = runTest {
        val path = temporary.newFile().absolutePath
        openRoom().useRoom { room ->
            seedRoom(room, roomImage(21))
            CompiledScenarioStore(context(), path).use { store ->
                CompiledScenarioStore(context(), path).use { other ->
                    val gateway = backend(room, store)
                    val competitor = backend(room, other)
                    room.withTransaction {
                        assertTrue(runCatching { gateway.importScenarioFromRoom(1) }.exceptionOrNull() is IllegalStateException)
                    }
                    gateway.importScenarioFromRoom(1)
                    room.withTransaction {
                        assertTrue(runCatching { gateway.exportScenarioToRoom(1) }.exceptionOrNull() is IllegalStateException)
                    }
                    val draft = editor(other)
                    draft.stage(ScenarioDelta.UpdateActionName(200, "Later"))
                    val reserved = CompletableDeferred<Unit>()
                    val resume = CompletableDeferred<Unit>()
                    gateway.afterReservationForTest = { reserved.complete(Unit); resume.await() }
                    val export = async(Dispatchers.IO) { gateway.exportScenarioToRoom(1) }
                    try {
                        reserved.await()
                        assertThrows(CsgEditConflictException::class.java) { draft.commit() }
                        assertThrows(CsgEditConflictException::class.java) { competitor.rollbackScenarioToRoom(1) }
                        assertThrows(CsgEditConflictException::class.java) { other.recoverScenario(1) }
                        assertTrue(runCatching { competitor.abandonInterruptedExport(1) }.exceptionOrNull() is CsgEditConflictException)
                        assertTrue(runCatching { competitor.exportScenarioToRoom(1) }.exceptionOrNull() is CsgEditConflictException)
                    } finally {
                        resume.complete(Unit)
                    }
                    assertEquals(1L, export.await())
                    assertTrue(draft.commit()!!.changed)
                }
            }
        }
    }

    @Test
    fun interruptedExportBeforeOrAfterRoomCommitRequiresExplicitReconciliation() = runTest {
        for (published in listOf(false, true)) {
            val path = temporary.newFile().absolutePath
            openRoom().useRoom { room ->
                seedRoom(room, roomImage(22))
                CompiledScenarioStore(context(), path).use { store ->
                    backend(room, store).importScenarioFromRoom(1)
                    val session = editor(store)
                    session.stage(ScenarioDelta.UpdateActionName(200, "Published"))
                    session.commit()
                    val export = store.reserveExport(1, false)!!
                    if (published) room.updateFromCompiledScenario(export.snapshot, export.roomAnchor!!, CompiledImageFiles(store.filesDir))
                    // Process exits here, after the reservation but before the second sidecar commit.
                }
                CompiledScenarioStore(context(), path).use { reopened ->
                    val gateway = backend(room, reopened)
                    assertThrows(CsgEditConflictException::class.java) { reopened.deleteScenario(1) }
                    assertTrue(gateway.abandonInterruptedExport(1))
                    assertFalse(gateway.abandonInterruptedExport(1))
                    assertTrue(runCatching { gateway.exportScenarioToRoom(1) }.exceptionOrNull() is CsgEditConflictException)
                    assertEquals(if (published) "Published" else "Tap Play",
                        room.scenarioDao().getCompleteScenario(1)!!.events.first().actions.first().action.name)
                }
            }
        }
    }

    @Test
    fun noOpsDoNotInvalidateSessionsAndUsageCannotCrossIncarnations() {
        CompiledScenarioStore(context(), null).use { store ->
            seed(store)
            var notifications = 0
            val session = EditorGraphSession(1, store, store.openLazy(1)!!) { notifications++ }
            val peer = editor(store)
            val run = session.revision
            session.stage(ScenarioDelta.UpdateActionName(200, "Tap Play"))
            assertFalse(session.commit()!!.changed)
            session.stage(ScenarioDelta.UpdateActionName(200, "Transient"))
            session.stage(ScenarioDelta.UpdateActionName(200, "Tap Play"))
            assertFalse(session.commit()!!.changed)
            assertEquals(0, notifications)
            assertEquals(0, store.pendingDeltaCount(1))
            assertEquals(run, session.revision)
            peer.stage(ScenarioDelta.UpdateActionName(200, "New"))
            peer.commit()
            session.stage(ScenarioDelta.UpdateActionName(200, "New"))
            assertThrows(CsgEditConflictException::class.java) { session.commit() }
            store.recordUsage(1, run, 55)
            assertEquals(1L, store.loadSnapshot(1)!!.startCount)
            store.deleteScenario(1)
            seed(store)
            assertThrows(CsgEditConflictException::class.java) { store.recordUsage(1, run, 66) }
            assertEquals(0L, store.loadSnapshot(1)!!.startCount)
        }
    }

    @Test
    fun finalBatchMustBeExecutableAndOnlyTheSerializedOperationsDriveIndexes() {
        CompiledScenarioStore(context(), null).use { store ->
            seed(store)
            val revision = store.openLazy(1)!!.revision
            for (invalid in listOf(ScenarioDelta.RemoveCondition(100), ScenarioDelta.RemoveAction(202),
                ScenarioDelta.UpdateConditionThreshold(100, 101), ScenarioDelta.UpsertCounter("score", Double.NaN))) {
                assertThrows(IllegalArgumentException::class.java) { store.appendDelta(1, invalid, revision) }
            }
            val edits = mutableListOf<ScenarioDelta>(ScenarioDelta.RemoveCondition(100), ScenarioDelta.RemoveAction(200))
            store.afterBaseReadForTest = { edits.clear() }
            store.appendDeltasBatch(1, edits, revision)
            store.afterBaseReadForTest = null
            assertEquals(0, store.getAssetRefCount("assets/play.png"))
            assertEquals(store.loadSnapshot(1)!!.buildSummaryHeader(), store.listOverviews().single())
        }
    }

    @Test
    fun ownerDriftIsDetectedEvenIfGlobalTotalsAreCorrect() {
        val path = temporary.newFile().absolutePath
        CompiledScenarioStore(context(), path).use { store ->
            seed(store)
            store.copyScenario(1, 2, "Other")
            writeRaw(path, "UPDATE csg_scenario_asset SET ref_count=2 WHERE scenario_id=1")
            assertEquals(2, store.getAssetRefCount("assets/play.png"))
            assertEquals(1, store.healthCheck().driftedAssetRefCount)
            store.reconcileAssetRefs()
            store.deleteScenario(1)
            assertEquals(1, store.getAssetRefCount("assets/play.png"))
            assertEquals(0, store.healthCheck().driftedAssetRefCount)
        }
    }

    @Test
    fun importRetainsRoomOriginalAndSweepRespectsCopiesRecoveryAndActiveReaders() = runTest {
        openRoom().useRoom { room ->
            val original = roomImage(23)
            seedRoom(room, original)
            CompiledScenarioStore(context(), null, compactionByteRatio = 100.0).use { store ->
                val gateway = backend(room, store)
                val read = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                gateway.afterRoomReadForTest = { read.complete(Unit); resume.await() }
                val importing = async(Dispatchers.IO) { gateway.importScenarioFromRoom(1) }
                read.await()
                val deleting = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    coordinator.withLock { original.delete() }
                }
                assertFalse(deleting.isCompleted)
                resume.complete(Unit)
                assertNotNull(importing.await())
                assertTrue(deleting.await())
                val mirror = File(store.filesDir, store.loadSnapshot(1)!!.uniqueImagePaths().single())
                gateway.copyScenario(1, 2, "Shared")
                val session = editor(store)
                session.stage(ScenarioDelta.RemoveCondition(100))
                session.stage(ScenarioDelta.RemoveAction(200))
                session.commit()
                gateway.reclaimImages()
                assertTrue(mirror.exists())
                gateway.withRuntimePlan(2) { _, _ ->
                    gateway.deleteScenario(2)
                    assertTrue(runCatching { gateway.reclaimImages() }.exceptionOrNull() is CsgEditConflictException)
                }
                gateway.reclaimImages()
                assertTrue(mirror.exists()) // still needed by recovery from the old base
                store.compact(1)
                gateway.reclaimImages()
                assertFalse(mirror.exists())
            }
        }
    }

    @Test
    fun cleanupRechecksRoomOwnershipAndDefersAnActiveReader() = runTest {
        openRoom().useRoom { room ->
            val original = roomImage(24)
            seedRoom(room, original)
            val path = temporary.newFile().absolutePath
            CompiledScenarioStore(context(), path).use { store ->
                val gateway = backend(room, store)
                gateway.importScenarioFromRoom(1)
                coordinator.retainForRead({ listOf(original.name) }) { Unit } // interrupted before release
                val abandoned = roomImage(25)
                store.queueRoomCleanup(original.name)
                store.queueRoomCleanup(abandoned.name)
                gateway.reclaimImages()
                assertTrue(original.exists())
                assertFalse(abandoned.exists())
                val session = editor(store)
                session.stage(ScenarioDelta.RemoveCondition(100))
                session.stage(ScenarioDelta.RemoveAction(200))
                session.commit()
                gateway.exportScenarioToRoom(1)
                assertTrue(original.exists())
                assertEquals(listOf(original.name), store.pendingRoomCleanup())
                assertTrue(room.scenarioDao().getImagePaths(1).isEmpty())
            }
            CompiledScenarioStore(context(), path).use { reopened ->
                val fresh = ConditionImageWrites()
                // Reproduce the bitmap repository's log-only failure, then retry.
                CompiledScenarioBackend(room, reopened, fresh) { }.reclaimImages()
                assertEquals(listOf(original.name), reopened.pendingRoomCleanup())
                CompiledScenarioBackend(room, reopened, fresh) { paths ->
                    paths.forEach { File(context().filesDir, it).delete() }
                }.reclaimImages()
                assertFalse(original.exists())
                assertTrue(reopened.pendingRoomCleanup().isEmpty())
            }
        }
    }

    @Test
    fun corruptSqliteHeaderIsPreservedInsteadOfRecreatingAnEmptySidecar() {
        val file = temporary.newFile()
        CompiledScenarioStore(context(), file.absolutePath).use { seed(it) }
        java.io.RandomAccessFile(file, "rw").use { it.write(ByteArray(16)) }
        val damaged = file.readBytes()
        val failure = runCatching {
            CompiledScenarioStore(context(), file.absolutePath).use { it.listOverviews() }
        }.exceptionOrNull()
        assertNotNull(failure)
        assertTrue(file.readBytes().contentEquals(damaged))
    }

    @Test
    fun v2UpgradeReplaysOnlyVerifiedRowsAndRetiresUnprotectedAuthorization() {
        val path = temporary.newFile().absolutePath
        val previous = CompiledScenarioStore(context(), path, compactionByteRatio = 100.0).use { store ->
            seed(store)
            store.appendDelta(1, ScenarioDelta.UpdateActionName(200, "From v2"), store.openLazy(1)!!.revision).revision
        }
        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("CREATE TABLE legacy AS SELECT id,version,name,summary_blob,snapshot_bytes,updated_at_ms," +
                "incarnation,head_revision,graph_version,head_seq,journal_bytes,'untrusted' AS room_anchor FROM csg_scenario")
            db.execSQL("DROP TABLE csg_scenario")
            db.execSQL("ALTER TABLE legacy RENAME TO csg_scenario")
            db.execSQL("CREATE UNIQUE INDEX legacy_id ON csg_scenario(id)")
            db.execSQL("DROP TABLE csg_image_folder")
            db.execSQL("DROP TABLE csg_room_cleanup")
            db.version = 2
        }
        CompiledScenarioStore(context(), path).use { store ->
            assertEquals("From v2", actionName(store.loadSnapshot(1)!!))
            assertEquals(0, store.pendingDeltaCount(1))
            assertNotEquals(previous.incarnation, store.openLazy(1)!!.revision.incarnation)
            assertThrows(CsgEditConflictException::class.java) { store.reserveExport(1, false) }
        }
    }

    @Test
    fun replacingBytesOfAnImageScheduledForRemovalConflictsBeforeDeletion() = runTest {
        openRoom().useRoom { room ->
            val original = roomImage(26)
            seedRoom(room, original)
            CompiledScenarioStore(context(), null).use { store ->
                val gateway = backend(room, store)
                gateway.importScenarioFromRoom(1)
                val session = editor(store)
                session.stage(ScenarioDelta.RemoveCondition(100))
                session.stage(ScenarioDelta.RemoveAction(200))
                session.commit()
                original.writeBytes(byteArrayOf(8, 7, 6, 5))
                assertTrue(runCatching { gateway.exportScenarioToRoom(1) }.exceptionOrNull() is CsgEditConflictException)
                assertEquals(listOf(original.name), room.scenarioDao().getImagePaths(1))
                gateway.reclaimImages()
                assertTrue(original.exists())
            }
        }
    }
}
