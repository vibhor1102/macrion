/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.core.domain.data

import android.os.Build

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider

import io.github.vibhor1102.macrion.core.base.identifier.DATABASE_ID_INSERTION
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.entity.EventEntity
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.core.database.entity.ScenarioEntity
import io.github.vibhor1102.macrion.core.domain.model.action.ActionTestsData
import io.github.vibhor1102.macrion.core.domain.model.condition.ConditionTestsData
import io.github.vibhor1102.macrion.core.domain.model.scenario.toScenarioEvents

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Database-backed tests for scenario metadata and usage accounting. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ScenarioDataSourceUsageTests {

    private lateinit var database: ClickDatabase
    private lateinit var dataSource: ScenarioDataSource
    private var scenarioId: Long = DATABASE_ID_INSERTION

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            ClickDatabase::class.java,
        ).allowMainThreadQueries().build()
        dataSource = ScenarioDataSource(database)
        runTest {
            scenarioId = database.scenarioDao().add(
                ScenarioEntity(
                    id = DATABASE_ID_INSERTION,
                    name = "Usage test",
                    detectionQuality = 1200,
                )
            )
        }
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun scenarioNameIsNullWhenTheScenarioDoesNotExist() = runTest {
        assertEquals("Usage test", dataSource.observeScenarioName(scenarioId).first())
        assertNull(dataSource.observeScenarioName(scenarioId + 1).first())
    }

    @Test
    fun keepScreenOnUsesTheSavedScenarioSetting() = runTest {
        assertFalse(dataSource.getKeepScreenOn(scenarioId))

        val scenario = checkNotNull(database.scenarioDao().getScenario(scenarioId)).scenario
        database.scenarioDao().update(scenario.copy(keepScreenOn = true))

        assertTrue(dataSource.getKeepScreenOn(scenarioId))
        assertFalse(dataSource.getKeepScreenOn(scenarioId + 1))
    }

    @Test
    fun startupAvailabilityIncludesScreenAndTriggerEvents() = runTest {
        val availability = dataSource.observeHasEnabledStartEvent(scenarioId)
        val events = database.eventDao()
        assertFalse(availability.first())

        for (type in listOf(EventType.IMAGE_EVENT, EventType.TRIGGER_EVENT)) {
            val event = EventEntity(
                id = DATABASE_ID_INSERTION,
                scenarioId = scenarioId,
                name = "Starter",
                conditionOperator = 0,
                priority = 0,
                enabledOnStart = false,
                type = type,
            )
            val saved = event.copy(id = events.addEvents(listOf(event)).single())
            assertFalse(availability.first())

            events.updateEvent(listOf(saved.copy(enabledOnStart = true)))
            assertTrue(availability.first())
            assertFalse(dataSource.observeHasEnabledStartEvent(scenarioId + 1).first())

            events.deleteEvents(listOf(saved))
            assertFalse(availability.first())
        }
    }

    @Test
    fun scenarioSummariesTrackEventInsertsAndDeletes() = runTest {
        val counts = Channel<Int>(Channel.UNLIMITED)
        backgroundScope.launch {
            dataSource.scenarios().collect { summaries -> counts.send(summaries.single().eventCount) }
        }
        assertEquals(0, counts.receive())

        val event = EventEntity(
            id = DATABASE_ID_INSERTION,
            scenarioId = scenarioId,
            name = "Screen event",
            conditionOperator = 0,
            priority = 0,
            type = EventType.IMAGE_EVENT,
        )
        val events = database.eventDao()
        val saved = event.copy(id = events.addEvents(listOf(event)).single())
        assertEquals(1, counts.receive())
        assertEquals(1, dataSource.getScenario(scenarioId)?.eventCount)
        assertEquals(saved, dataSource.getEvent(scenarioId, saved.id)?.event)
        assertNull(dataSource.getEvent(scenarioId + 1, saved.id))

        events.deleteEvents(listOf(saved))
        assertEquals(0, counts.receive())
    }

    @Test
    fun jointEventReadsRetainPriorityWithinEachEventType() = runTest {
        val screenEvent = EventEntity(DATABASE_ID_INSERTION, scenarioId, "Screen 1", 0, 1, type = EventType.IMAGE_EVENT)
        val triggerEvent = EventEntity(DATABASE_ID_INSERTION, scenarioId, "Trigger 1", 0, 1, type = EventType.TRIGGER_EVENT)
        database.eventDao().addEvents(listOf(
            screenEvent,
            triggerEvent,
            triggerEvent.copy(name = "Trigger 0", priority = 0),
            screenEvent.copy(name = "Screen 0", priority = 0),
        ))

        val observed = dataSource.observeScenarioEvents(scenarioId).first().toScenarioEvents()
        val snapshot = checkNotNull(dataSource.getScenarioContent(scenarioId))

        assertEquals(listOf("Screen 0", "Screen 1"), observed.screenEvents.map { it.name })
        assertEquals(listOf("Trigger 0", "Trigger 1"), observed.triggerEvents.map { it.name })
        assertEquals(observed.screenEvents, snapshot.screenEvents)
        assertEquals(observed.triggerEvents, snapshot.triggerEvents)
        assertEquals(4, snapshot.scenario.eventCount)
    }

    @Test
    fun eventLabelsUseTheRequestedScenarioAndOrderForEachEventType() = runTest {
        val otherScenarioId = database.scenarioDao().add(
            ScenarioEntity(id = DATABASE_ID_INSERTION, name = "Other scenario", detectionQuality = 1200),
        )
        val screen = EventEntity(DATABASE_ID_INSERTION, scenarioId, "Z screen", 0, 0, type = EventType.IMAGE_EVENT)
        val trigger = EventEntity(DATABASE_ID_INSERTION, scenarioId, "Z trigger", 0, 0, type = EventType.TRIGGER_EVENT)
        val events = database.eventDao()
        val ids = events.addEvents(listOf(
            trigger, screen, trigger.copy(name = "A trigger", priority = 1),
            screen.copy(name = "A screen", priority = 1),
            screen.copy(scenarioId = otherScenarioId),
            trigger.copy(scenarioId = otherScenarioId),
        ))

        assertEquals(
            listOf(ids[1] to "Z screen", ids[3] to "A screen"),
            dataSource.observeScreenEventLabels(scenarioId).first().map { it.id to it.name },
        )
        assertEquals(
            listOf(ids[2] to "A trigger", ids[0] to "Z trigger"),
            dataSource.observeTriggerEventLabels(scenarioId).first().map { it.id to it.name },
        )

        events.updateEvent(listOf(screen.copy(id = ids[1], name = "Renamed screen")))
        assertEquals("Renamed screen", dataSource.observeScreenEventLabels(scenarioId).first().first().name)
    }

    @Test
    fun savedCopyAvailabilityAndLegacyImageCountsReadOnlyTheMatchingRows() = runTest {
        val screen = EventEntity(DATABASE_ID_INSERTION, scenarioId, "Screen", 0, 0, type = EventType.IMAGE_EVENT)
        val screenId = database.eventDao().addEvents(listOf(screen)).single()
        assertTrue(dataSource.observeHasScreenEvents().first())
        assertFalse(dataSource.observeHasTriggerEvents().first())
        assertFalse(dataSource.observeHasActions().first())

        val conditions = database.conditionDao()
        val oldImage = ConditionTestsData.getNewImageConditionEntity(
            id = DATABASE_ID_INSERTION, eventId = screenId, path = "old-image.raw",
        )
        conditions.addConditions(listOf(oldImage, oldImage.copy(path = "new-image.png")))
        assertEquals(1, dataSource.observeLegacyImageConditionCount().first())
        assertFalse(dataSource.observeHasTriggerConditions().first())

        val triggerId = database.eventDao().addEvents(listOf(screen.copy(type = EventType.TRIGGER_EVENT))).single()
        conditions.addConditions(listOf(ConditionTestsData.getNewTimerReachedConditionEntity(eventId = triggerId)))
        database.actionDao().addActions(listOf(ActionTestsData.getNewPauseEntity(eventId = screenId).action))
        assertTrue(dataSource.observeHasTriggerEvents().first())
        assertTrue(dataSource.observeHasTriggerConditions().first())
        assertTrue(dataSource.observeHasActions().first())

        dataSource.updateLegacyImageConditionPath("old-image.raw", "converted.png")
        assertEquals(0, dataSource.observeLegacyImageConditionCount().first())
    }

    @Test
    fun markAsUsed_twice_persistsOneAccumulatedStatistic() = runTest {
        val startedAt = System.currentTimeMillis()

        dataSource.markAsUsed(scenarioId)
        dataSource.markAsUsed(scenarioId)

        val statistics = database.scenarioDao().getScenarioStats(scenarioId)
        assertEquals(1, statistics.size)
        assertEquals(2L, statistics.single().startCount)
        assertTrue(statistics.single().lastStartTimestampMs >= startedAt)
    }

    @Test
    fun markAsUsed_concurrently_preservesEveryIncrement() = runTest {
        coroutineScope {
            List(16) {
                async(Dispatchers.Default) { dataSource.markAsUsed(scenarioId) }
            }.awaitAll()
        }

        val statistics = database.scenarioDao().getScenarioStats(scenarioId)
        assertEquals(1, statistics.size)
        assertEquals(16L, statistics.single().startCount)
    }
}
