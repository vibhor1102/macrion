/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.domain.graph

import android.content.Context
import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.gesture.SwipeNode
import io.github.vibhor1102.macrion.core.base.gesture.SwipePath
import io.github.vibhor1102.macrion.core.base.gesture.SwipePoint
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.ActionEntity
import io.github.vibhor1102.macrion.core.database.entity.ActionType
import io.github.vibhor1102.macrion.core.database.entity.ChangeCounterOperationType
import io.github.vibhor1102.macrion.core.database.entity.ClickPositionType
import io.github.vibhor1102.macrion.core.database.entity.CompleteActionEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteEventEntity
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import io.github.vibhor1102.macrion.core.database.entity.CounterComparisonOperation
import io.github.vibhor1102.macrion.core.database.entity.CounterOperationConditionPositionType
import io.github.vibhor1102.macrion.core.database.entity.CounterOperationValueType
import io.github.vibhor1102.macrion.core.database.entity.CountersEntity
import io.github.vibhor1102.macrion.core.database.entity.EventEntity
import io.github.vibhor1102.macrion.core.database.entity.EventToggleEntity
import io.github.vibhor1102.macrion.core.database.entity.EventToggleType
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.core.database.entity.IntentExtraEntity
import io.github.vibhor1102.macrion.core.database.entity.IntentExtraType
import io.github.vibhor1102.macrion.core.database.entity.NumberFormatType
import io.github.vibhor1102.macrion.core.database.entity.PositionCountersEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioFolderEntity
import io.github.vibhor1102.macrion.core.database.entity.ScenarioStatsEntity
import io.github.vibhor1102.macrion.core.database.entity.SplitActionItemEntity
import io.github.vibhor1102.macrion.core.database.entity.SystemActionType
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class CompiledScenarioGraphTest {

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun buildRichScenario(scenarioId: Long = 1L): CompleteScenario {
        val curve = SwipePath(
            listOf(
                SwipeNode(SwipePoint(10f, 20f), controlIn = null, controlOut = SwipePoint(30f, 40f)),
                SwipeNode(SwipePoint(100f, 120f), controlIn = SwipePoint(80f, 90f), controlOut = SwipePoint(130f, 140f)),
                SwipeNode(SwipePoint(200f, 220f), controlIn = SwipePoint(180f, 190f), controlOut = null),
            )
        )
        val scenario = ScenarioEntity(
            id = scenarioId,
            name = "Full Spectrum 🎯",
            detectionQuality = 750,
            computeRate = 12.5,
            randomize = true,
            keepScreenOn = true,
            folders = listOf(ScenarioFolderEntity("Main", 0), ScenarioFolderEntity("Empty 📁", 2)),
        )
        val event1 = CompleteEventEntity(
            event = EventEntity(10L, scenarioId, "Screen Ev 1", 1, 0, true, EventType.IMAGE_EVENT, true, 250L, "Main"),
            conditions = listOf(
                ConditionEntity(
                    id = 100L, eventId = 10L, name = "Img 1", type = ConditionType.ON_IMAGE_DETECTED,
                    priority = 0, shouldBeDetected = true, computeRate = 5.0,
                    path = "assets/shared_btn.png", areaLeft = 10, areaTop = 20, areaRight = 110, areaBottom = 80,
                    threshold = 4, detectionType = 2, detectionAreaLeft = 0, detectionAreaTop = 0,
                    detectionAreaRight = 1080, detectionAreaBottom = 2400,
                ),
                ConditionEntity(
                    id = 101L, eventId = 10L, name = "Color", type = ConditionType.ON_COLOR_DETECTED,
                    priority = 1, shouldBeDetected = false, computeRate = 0.0,
                    threshold = 8, colorRgba = 0xFF112233.toInt(),
                    detectionAreaLeft = 5, detectionAreaTop = 5, detectionAreaRight = 50, detectionAreaBottom = 50,
                ),
                ConditionEntity(
                    id = 102L, eventId = 10L, name = "Number", type = ConditionType.ON_NUMBER_DETECTED,
                    priority = 2, shouldBeDetected = true, computeRate = 1.5,
                    threshold = 10, detectionAreaLeft = 10, detectionAreaTop = 10, detectionAreaRight = 200, detectionAreaBottom = 60,
                    numberCounterComparisonOperation = CounterComparisonOperation.GREATER_OR_EQUALS,
                    numberCounterOperationValueType = CounterOperationValueType.NUMBER,
                    numberCounterValue = 42.75,
                    numberFormatType = NumberFormatType.DOT_DECIMAL,
                ),
                ConditionEntity(
                    id = 103L, eventId = 10L, name = "Text", type = ConditionType.ON_TEXT_DETECTED,
                    priority = 3, shouldBeDetected = true, computeRate = 0.0,
                    threshold = 15, detectionAreaLeft = 0, detectionAreaTop = 100, detectionAreaRight = 500, detectionAreaBottom = 200,
                    textToDetect = "Continue →", textAlphabet = "LATIN",
                ),
            ),
            actions = listOf(
                CompleteActionEntity(
                    action = ActionEntity(
                        id = 200L, eventId = 10L, priority = 0, name = "Click Cond", type = ActionType.CLICK,
                        clickPositionType = ClickPositionType.ON_DETECTED_CONDITION,
                        clickOnConditionId = 100L, pressDuration = 60L, clickOffsetX = 4, clickOffsetY = -2,
                        waitBeforeMs = 15L, waitAfterMs = 25L,
                        positionCounters = PositionCountersEntity("cx", null),
                    )
                ),
                CompleteActionEntity(
                    action = ActionEntity(
                        id = 201L, eventId = 10L, priority = 1, name = "Curved Swipe", type = ActionType.SWIPE,
                        fromX = 10, fromY = 20, toX = 200, toY = 220, swipeDuration = 350L, swipePath = curve,
                        waitBeforeMs = 5L, waitAfterMs = 10L,
                        fromCounters = PositionCountersEntity("fx", "fy"),
                        toCounters = PositionCountersEntity(null, "ty"),
                    )
                ),
                CompleteActionEntity(
                    action = ActionEntity(
                        id = 202L, eventId = 10L, priority = 2, name = "Pause", type = ActionType.PAUSE,
                        pauseDuration = 500L,
                    )
                ),
                CompleteActionEntity(
                    action = ActionEntity(
                        id = 203L, eventId = 10L, priority = 3, name = "Intent", type = ActionType.INTENT,
                        isAdvanced = true, isBroadcast = false, intentAction = "android.intent.action.VIEW",
                        componentName = "com.example/.MainActivity", flags = 0x10000000,
                    ),
                    intentExtras = listOf(
                        IntentExtraEntity(300L, 203L, IntentExtraType.STRING, "key_s", "val_s"),
                        IntentExtraEntity(301L, 203L, IntentExtraType.INTEGER, "key_i", "99"),
                    ),
                ),
                CompleteActionEntity(
                    action = ActionEntity(
                        id = 204L, eventId = 10L, priority = 4, name = "Toggle", type = ActionType.TOGGLE_EVENT,
                        toggleAll = false, toggleAllType = EventToggleType.TOGGLE,
                    ),
                    eventsToggle = listOf(
                        EventToggleEntity(400L, 204L, EventToggleType.DISABLE, 11L),
                    ),
                ),
                CompleteActionEntity(
                    action = ActionEntity(
                        id = 205L, eventId = 10L, priority = 5, name = "Counter", type = ActionType.CHANGE_COUNTER,
                        counterName = "score", counterOperation = ChangeCounterOperationType.SET,
                        counterOperationValueType = CounterOperationValueType.CONDITION,
                        counterOperationConditionId = 100L,
                        counterOperationConditionPositionType = CounterOperationConditionPositionType.CONDITION_CENTER_X,
                    )
                ),
                CompleteActionEntity(
                    action = ActionEntity(
                        id = 206L, eventId = 10L, priority = 6, name = "Notify", type = ActionType.NOTIFICATION,
                        notificationMessageText = "Done!", notificationImportance = 3,
                    )
                ),
                CompleteActionEntity(
                    action = ActionEntity(
                        id = 207L, eventId = 10L, priority = 7, name = "Back", type = ActionType.SYSTEM,
                        systemActionType = SystemActionType.BACK,
                    )
                ),
                CompleteActionEntity(
                    action = ActionEntity(
                        id = 208L, eventId = 10L, priority = 8, name = "Type", type = ActionType.TEXT,
                        textValue = "hello", textValidateInput = true,
                    )
                ),
                CompleteActionEntity(
                    action = ActionEntity(
                        id = 209L, eventId = 10L, priority = 9, name = "Ext", type = ActionType.EXTERNAL_ACTION,
                        externalActionName = "plugin.fire",
                    )
                ),
                CompleteActionEntity(
                    action = ActionEntity(
                        id = 210L, eventId = 10L, priority = 10, name = "Sound", type = ActionType.PLAY_SOUND,
                        soundUri = "content://media/1", soundTitle = "Ding",
                    )
                ),
                CompleteActionEntity(
                    action = ActionEntity(
                        id = 211L, eventId = 10L, priority = 11, name = "Shot", type = ActionType.CAPTURE_SCREENSHOT,
                        screenshotFolderUri = "content://tree/abc", screenshotFolderName = "Captures",
                    )
                ),
                CompleteActionEntity(
                    action = ActionEntity(
                        id = 212L, eventId = 10L, priority = 12, name = "Split", type = ActionType.SPLIT_ACTION,
                    ),
                    splitItems = listOf(
                        SplitActionItemEntity(
                            id = 500L, actionId = 212L, name = "Stroke 1", priority = 0, type = ActionType.SWIPE,
                            fromX = 10, fromY = 10, toX = 50, toY = 50, duration = 200L, swipePath = curve,
                            startOffset = 10L, waitAfterMs = 20L,
                            fromCounters = PositionCountersEntity("a", "b"),
                        ),
                        SplitActionItemEntity(
                            id = 501L, actionId = 212L, name = "Tap 2", priority = 1, type = ActionType.CLICK,
                            clickPositionType = ClickPositionType.ON_DETECTED_CONDITION,
                            clickOnConditionId = 100L, clickOffsetX = 1, clickOffsetY = 2,
                            fromX = 30, fromY = 40, duration = 50L, startOffset = 0L,
                        ),
                    ),
                ),
            ),
        )
        val event2 = CompleteEventEntity(
            event = EventEntity(11L, scenarioId, "Trigger Ev", 1, -1, false, EventType.TRIGGER_EVENT, null, null, null),
            conditions = listOf(
                ConditionEntity(
                    id = 110L, eventId = 11L, name = "Bcast", type = ConditionType.ON_BROADCAST_RECEIVED,
                    priority = 0, broadcastAction = "com.example.GO",
                ),
                ConditionEntity(
                    id = 111L, eventId = 11L, name = "Ctr", type = ConditionType.ON_COUNTER_REACHED,
                    priority = 0, counterName = "score",
                    counterComparisonOperation = CounterComparisonOperation.EQUALS,
                    counterOperationValueType = CounterOperationValueType.COUNTER,
                    counterOperationCounterName = "target",
                ),
                ConditionEntity(
                    id = 112L, eventId = 11L, name = "Timer", type = ConditionType.ON_TIMER_REACHED,
                    priority = 0, timerValueMs = 5000L, restartWhenReached = true,
                ),
            ),
            actions = emptyList(),
        )
        val counters = listOf(
            CountersEntity("score", scenarioId, 1.5),
            CountersEntity("target", scenarioId, 10.0),
        )
        return CompleteScenario(scenario, listOf(event1, event2), counters)
    }

    @Test
    fun losslessRoundTripCoversAll7ConditionsAll13ActionsAndBinaryCodec() {
        val original = buildRichScenario()
        val stats = ScenarioStatsEntity(id = 1L, scenarioId = 1L, lastStartTimestampMs = 123456L, startCount = 7L)

        val compiled = ClickDatabaseBridge.compileFromCompleteScenario(original, stats)
        val encoded = compiled.encode()
        val decoded = CompiledScenarioSnapshot.decode(encoded, verifyCrc = true)
        val roundTripped = ClickDatabaseBridge.materializeCompleteScenario(decoded)

        assertEquals(original, roundTripped)
        assertEquals(stats.lastStartTimestampMs, decoded.lastStartTimestampMs)
        assertEquals(stats.startCount, decoded.startCount)
        assertEquals(1, decoded.uniqueImagePaths().size)
        assertEquals("assets/shared_btn.png", decoded.uniqueImagePaths()[0])
    }

    @Test
    fun realRoomClickDatabaseRoundTripIsLossless() = runTest {
        val db = Room.inMemoryDatabaseBuilder(context(), ClickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val original = buildRichScenario(scenarioId = 1L)
            val compiled = ClickDatabaseBridge.compileFromCompleteScenario(
                original,
                ScenarioStatsEntity(0L, 1L, 999L, 3L),
            )
            ClickDatabaseBridge.exportToClickDatabase(db, compiled, assignNewScenarioId = false)

            val recompiled = requireNotNull(ClickDatabaseBridge.compileFromClickDatabase(db, 1L))
            val backFromRoom = ClickDatabaseBridge.materializeCompleteScenario(recompiled)
            assertEquals(original, backFromRoom)
            assertEquals(999L, recompiled.lastStartTimestampMs)
            assertEquals(3L, recompiled.startCount)
        } finally {
            db.close()
        }
    }

    @Test
    fun structuralSharingReusesUntouchedArraysAcrossMetadataAndFieldPatches() {
        val base = ClickDatabaseBridge.compileFromCompleteScenario(buildRichScenario())
        val metaUpdated = base.withMetadata(newName = "Renamed")
        assertSame(base.events, metaUpdated.events)
        assertSame(base.conditions, metaUpdated.conditions)
        assertSame(base.actions, metaUpdated.actions)
        assertSame(base.intentExtras, metaUpdated.intentExtras)
        assertSame(base.eventToggles, metaUpdated.eventToggles)
        assertSame(base.splitItems, metaUpdated.splitItems)
        assertSame(base.counters, metaUpdated.counters)
        assertSame(base.folders, metaUpdated.folders)
        assertEquals("Renamed", metaUpdated.name)
        assertEquals("Full Spectrum 🎯", base.name)

        val actionRenamed = applyDelta(base, ScenarioDelta.UpdateActionName(200L, "Tap Start"))
        assertSame(base.events, actionRenamed.events)
        assertSame(base.conditions, actionRenamed.conditions)
        assertSame(base.actions.payloadBytes, actionRenamed.actions.payloadBytes)
        assertSame(base.actions.dbIds, actionRenamed.actions.dbIds)
        assertEquals("Tap Start", ClickDatabaseBridge.materializeAction(actionRenamed, 0).action.name)
    }

    @Test
    fun lazyHandleDefersGraphDecodeUntilSnapshotRequested() {
        CompiledScenarioStore(context(), databaseName = null).use { store ->
            store.putSnapshot(ClickDatabaseBridge.compileFromCompleteScenario(buildRichScenario()))
            val handle = requireNotNull(store.openLazy(1L))
            assertFalse(handle.isMaterialized)
            assertEquals("Full Spectrum 🎯", handle.summary.name)
            assertEquals(2, handle.summary.eventCount)
            assertEquals(7, handle.summary.conditionCount)
            assertEquals(13, handle.summary.actionCount)
            assertFalse(handle.isMaterialized)

            val snap = handle.snapshot()
            assertTrue(handle.isMaterialized)
            assertEquals(2, snap.events.size)
            assertEquals("Screen Ev 1", ClickDatabaseBridge.materializeEvent(snap, 0).event.name)
        }
    }

    @Test
    fun adversarialDeleteEventCascadesTogglesAndNullsConditionRefs() {
        val base = ClickDatabaseBridge.compileFromCompleteScenario(buildRichScenario())
        // Removing event 11 should cascade-delete toggle in action 204 targeting event 11
        val afterRemoveTrigger = applyDelta(base, ScenarioDelta.RemoveEvent(11L))
        assertEquals(1, afterRemoveTrigger.events.size)
        assertEquals(0, afterRemoveTrigger.eventToggles.size)

        // Removing condition 100 should SET NULL on clickOnConditionId (200), counterOperationConditionId (205), and split item (501)
        val afterRemoveCond = applyDelta(afterRemoveTrigger, ScenarioDelta.RemoveCondition(100L))
        val mat = ClickDatabaseBridge.materializeCompleteScenario(afterRemoveCond)
        val ev1 = mat.events.first()
        assertNull(ev1.actions.first { it.action.id == 200L }.action.clickOnConditionId)
        assertNull(ev1.actions.first { it.action.id == 205L }.action.counterOperationConditionId)
        assertNull(ev1.actions.first { it.action.id == 212L }.splitItems.first { it.id == 501L }.clickOnConditionId)
    }

    @Test
    fun adversarialReorderWithPartialAndDuplicateIdsNeverDropsEvents() {
        val base = ClickDatabaseBridge.compileFromCompleteScenario(buildRichScenario())
        val reordered = applyDelta(base, ScenarioDelta.ReorderEvents(longArrayOf(11L, 11L, 999L)))
        assertEquals(2, reordered.events.size)
        assertEquals(listOf(11L, 10L), reordered.events.dbIds.toList())
    }

    @Test
    fun sidecarAssetRefCountsSurviveCopyAndDeletion() {
        CompiledScenarioStore(context(), databaseName = null).use { store ->
            val snap = ClickDatabaseBridge.compileFromCompleteScenario(buildRichScenario(1L))
            store.putSnapshot(snap)
            assertEquals(1, store.getAssetRefCount("assets/shared_btn.png"))

            store.copyScenario(sourceScenarioId = 1L, newScenarioId = 2L, newName = "Copy")
            assertEquals(2, store.getAssetRefCount("assets/shared_btn.png"))

            assertTrue(store.deleteScenario(1L))
            assertEquals(1, store.getAssetRefCount("assets/shared_btn.png"))

            assertTrue(store.deleteScenario(2L))
            assertEquals(0, store.getAssetRefCount("assets/shared_btn.png"))
        }
    }

    @Test
    fun corruptDeltaFrameIsRejectedAndRecoveredWithoutLosingValidState() {
        CompiledScenarioStore(context(), databaseName = null).use { store ->
            store.putSnapshot(ClickDatabaseBridge.compileFromCompleteScenario(buildRichScenario(1L)))
            val first = store.appendDelta(1L, ScenarioDelta.UpdateActionName(200L, "Valid Edit 1"), store.openLazy(1L)!!.revision)
            store.appendDelta(1L, ScenarioDelta.UpdateActionName(200L, "Valid Edit 2"), first.revision)

            // Inject a torn/corrupt frame at seq 3
            val badPayload = byteArrayOf(0x01, 0x02, 0x03, 0x04)
            store.injectRawDeltaForTest(1L, seq = 3L, baseVersion = 1L, crc32 = 0xDEADBEEF.toInt(), payload = badPayload)

            try {
                store.loadSnapshot(1L)
                fail("Expected CsgCorruptException on corrupt delta frame")
            } catch (_: CsgCorruptException) {
                // Expected
            }

            val report = store.recoverScenario(1L)
            assertTrue(report.baseSnapshotValid)
            assertEquals(3, report.batchesScanned)
            assertEquals(2, report.validBatchesRetained)
            assertEquals(1L, report.discardedOrMissingBatches)

            val recovered = requireNotNull(store.loadSnapshot(1L))
            assertEquals("Valid Edit 2", ClickDatabaseBridge.materializeAction(recovered, 0).action.name)
        }
    }

    @Test
    fun automaticCompactionFoldsDeltasWhenThresholdReached() {
        CompiledScenarioStore(context(), databaseName = null, compactionDeltaThreshold = 4).use { store ->
            store.putSnapshot(ClickDatabaseBridge.compileFromCompleteScenario(buildRichScenario(1L)))
            var revision = store.openLazy(1L)!!.revision
            repeat(3) { i ->
                val res = store.appendDelta(1L, ScenarioDelta.UpdateActionName(200L, "Name $i"), revision)
                revision = res.revision
                assertFalse(res.compacted)
            }
            val fourth = store.appendDelta(1L, ScenarioDelta.UpdateActionName(200L, "Final"), revision)
            assertTrue(fourth.compacted)
            assertEquals(0, store.pendingDeltaCount(1L))
            val loaded = requireNotNull(store.loadSnapshot(1L))
            assertEquals("Final", ClickDatabaseBridge.materializeAction(loaded, 0).action.name)
            assertEquals(5L, loaded.version)
        }
    }

    @Test
    fun corruptBaseSnapshotBlobFailsClosedOnCrcMismatch() {
        val encoded = ClickDatabaseBridge.compileFromCompleteScenario(buildRichScenario()).encode()
        encoded[encoded.size - 1] = (encoded[encoded.size - 1].toInt() xor 0xFF).toByte()
        try {
            CompiledScenarioSnapshot.decode(encoded, verifyCrc = true)
            fail("Expected CsgCorruptException on bit-flipped snapshot blob")
        } catch (_: CsgCorruptException) {
            // Expected
        }
    }

    @Test
    fun baseSnapshotCanSpanSeveralCursorChunks() {
        val original = buildRichScenario()
        val complete = original.copy(events = original.events.map { event ->
            event.copy(actions = event.actions.map { action ->
                action.copy(action = action.action.copy(name = "${action.action.id}-" + "x".repeat(96 * 1024)))
            })
        })
        val snapshot = ClickDatabaseBridge.compileFromCompleteScenario(complete)
        assertTrue(snapshot.encode().size > 1024 * 1024)
        CompiledScenarioStore(context(), databaseName = null).use { store ->
            store.putSnapshot(snapshot)
            assertEquals(complete, ClickDatabaseBridge.materializeCompleteScenario(store.loadSnapshot(1L)!!))
        }
    }

    @Test
    fun runtimeGraphIndexBuildsDenseEvaluationAndReverseDependencyLists() {
        val snap = ClickDatabaseBridge.compileFromCompleteScenario(buildRichScenario())
        val idx = snap.runtimeIndex
        assertEquals(listOf(0), idx.screenEventOrder.toList())
        assertEquals(listOf(1), idx.triggerEventOrder.toList())
        // Event 1 (id=11) is toggled by action 4 (id=204)
        val togglers = idx.reverseToggleActions.sliceArray(idx.reverseToggleStart[1] until idx.reverseToggleStart[2])
        assertEquals(listOf(4), togglers.toList())
        // Condition 0 (id=100) is referenced by actions 0 (id=200) and 5 (id=205)
        val condRefs = idx.reverseCondActions.sliceArray(idx.reverseCondStart[0] until idx.reverseCondStart[1])
        assertEquals(listOf(0, 5), condRefs.toList())
        assertNotNull(idx.uniqueImagePathIds)
    }
}

internal inline fun <T> ClickDatabase.useRoom(block: (ClickDatabase) -> T): T = try {
    block(this)
} finally {
    close()
}
