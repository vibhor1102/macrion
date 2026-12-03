/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.core.domain.data

import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.core.domain.Repository
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.intent.IntentExtra
import io.github.vibhor1102.macrion.core.domain.model.action.toggleevent.EventToggle
import io.github.vibhor1102.macrion.core.domain.model.condition.ConditionTestsData
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.toDomain
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class ScenarioContentWriterTests {

    @Test
    fun confirmedDeleteFinishesImageCleanupWhenItsCallerIsCancelled() = runTest {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ClickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dataSource = ScenarioDataSource(database)
            val scenario = Scenario(Identifier(tempId = 1), "To delete", 600)
            val path = "detached.png"
            val id = requireNotNull(dataSource.addCompleteScenario(
                scenario, listOf(event(scenario.id, Identifier(tempId = 2), path)), emptyList(),
            ))
            var cleanupFinished = false
            lateinit var deletion: Job
            deletion = launch(start = CoroutineStart.LAZY) {
                dataSource.deleteScenario(Identifier(databaseId = id)) { paths ->
                    deletion.cancel()
                    delay(1)
                    assertEquals(listOf(path), paths)
                    assertTrue(dataSource.getReferencedImagePaths(paths).isEmpty())
                    cleanupFinished = true
                }
            }
            deletion.join()

            assertTrue(deletion.isCancelled)
            assertTrue(cleanupFinished)
            assertNull(dataSource.getScenarioContent(id))
        } finally {
            database.close()
        }
    }

    @Test
    fun imageCleanupFailureDoesNotReportCommittedWritesAsFailed() = runTest {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ClickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dataSource = ScenarioDataSource(database)
            val scenario = Scenario(Identifier(tempId = 1), "Original", 600)
            val scenarioId = requireNotNull(dataSource.addCompleteScenario(scenario, emptyList(), emptyList()))
            val edited = scenario.copy(id = Identifier(databaseId = scenarioId), name = "Saved edits")

            assertTrue(dataSource.updateScenario(edited, emptyList(), emptyList()) {
                throw IOException("Temporary image cleanup failure")
            })
            assertEquals(edited.name, dataSource.getScenarioContent(scenarioId)?.scenario?.name)
        } finally {
            database.close()
        }
    }

    @Test
    fun aSavedCopyKeepsItsImageReferenceWhenTheSourceIsDeleted() = runTest {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ClickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dataSource = ScenarioDataSource(database)
            val original = Scenario(Identifier(tempId = 1), "Original", 600)
            val sourceId = requireNotNull(dataSource.addCompleteScenario(
                original, listOf(event(original.id, Identifier(tempId = 2), "shared.png")), emptyList(),
            ))
            val copyId = requireNotNull(dataSource.copyScenario(sourceId, "Copy"))

            dataSource.deleteScenario(Identifier(databaseId = sourceId)) { paths ->
                assertEquals(listOf("shared.png"), paths)
                assertEquals(setOf("shared.png"), dataSource.getReferencedImagePaths(paths))
            }

            val copy = requireNotNull(dataSource.getScenarioContent(copyId))
            assertEquals("Copy", copy.scenario.name)
            val copiedEvent = copy.screenEvents.single()
            val condition = copiedEvent.conditions.single() as ScreenCondition.Image
            assertEquals("shared.png", condition.path)
            assertEquals(condition.id, (copiedEvent.actions.single() as Click).clickOnConditionId)
            assertEquals(null, dataSource.copyScenario(sourceId, "Missing source"))
        } finally {
            database.close()
        }
    }

    @Test
    fun anIgnoredParentInsertCannotReturnASuccessfulCopyId() = runTest {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ClickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dataSource = ScenarioDataSource(database)
            val source = Scenario(Identifier(tempId = 1), "Source", 600)
            val sourceId = requireNotNull(dataSource.addCompleteScenario(source, emptyList(), emptyList()))
            database.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER ignore_scenario_insert BEFORE INSERT ON scenario_table BEGIN SELECT RAISE(IGNORE); END",
            )

            assertNull(dataSource.copyScenario(sourceId, "Rejected copy"))
            assertEquals(sourceId, database.scenarioDao().getScenarioSummaries().first().single().scenario.id)
        } finally {
            database.close()
        }
    }

    @Test
    fun anIgnoredActionInsertRollsBackTheWholeSmartCopy() = runTest {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ClickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dataSource = ScenarioDataSource(database)
            val source = Scenario(Identifier(tempId = 1), "Source", 600)
            val sourceId = requireNotNull(dataSource.addCompleteScenario(
                source, listOf(event(source.id, Identifier(tempId = 2), "source.png")), emptyList(),
            ))
            database.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER ignore_action_insert BEFORE INSERT ON action_table BEGIN SELECT RAISE(IGNORE); END",
            )

            assertNull(dataSource.copyScenario(sourceId, "Incomplete copy"))
            assertEquals(sourceId, database.scenarioDao().getScenarioSummaries().first().single().scenario.id)
            assertEquals(1, dataSource.getScenarioContent(sourceId)?.screenEvents?.single()?.actions?.size)
        } finally {
            database.close()
        }
    }

    @Test
    fun duplicateTemporaryIdentifiersAcrossEventsCannotRepointReferences() = runTest {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ClickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dataSource = ScenarioDataSource(database)
            val scenario = Scenario(Identifier(tempId = 1), "Two events", 600)
            val first = event(scenario.id, Identifier(tempId = 2), "first.png")
            val second = event(scenario.id, Identifier(tempId = 5), "second.png")

            // Both events use the same temporary condition ID.
            assertNull(dataSource.addCompleteScenario(scenario, listOf(first, second), emptyList()))
            assertTrue(database.scenarioDao().getScenarioSummaries().first().isEmpty())

            val secondCondition = (second.conditions.single() as ScreenCondition.Image).copy(id = Identifier(tempId = 6))
            val secondClick = (second.actions.single() as Click).copy(clickOnConditionId = secondCondition.id)
            val duplicateAction = second.copy(conditions = listOf(secondCondition), actions = listOf(secondClick))

            // Distinct conditions, but the actions still share a temporary ID.
            assertNull(dataSource.addCompleteScenario(scenario, listOf(first, duplicateAction), emptyList()))
            assertTrue(database.scenarioDao().getScenarioSummaries().first().isEmpty())
        } finally {
            database.close()
        }
    }

    @Test
    fun aStaleConditionRollsBackScenarioFieldsAndPreservesTheCurrentImage() = runTest {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ClickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dataSource = ScenarioDataSource(database)
            val original = Scenario(Identifier(tempId = 1), "Original", 600)
            val id = requireNotNull(dataSource.addCompleteScenario(
                original, listOf(event(original.id, Identifier(tempId = 2), "original.png")), emptyList(),
            ))
            val draft = requireNotNull(dataSource.getScenarioContent(id))
            val replacement = event(draft.scenario.id, draft.screenEvents.single().id, "replacement.png")
            assertTrue(dataSource.updateScenario(
                draft.scenario.copy(name = "Current"), listOf(replacement), emptyList(),
            ) {})
            val current = requireNotNull(dataSource.getScenarioContent(id))
            var cleanupCalled = false

            assertFalse(dataSource.updateScenario(
                draft.scenario.copy(name = "Stale"), draft.screenEvents, emptyList(),
            ) { cleanupCalled = true })

            assertFalse(cleanupCalled)
            assertEquals(current, dataSource.getScenarioContent(id))
            assertEquals(setOf("replacement.png"), dataSource.getReferencedImagePaths(listOf("replacement.png")))
        } finally {
            database.close()
        }
    }

    @Test
    fun saveResolvesCurrentConditionIdsAndReportsRemovedPathsAfterCommit() = runTest {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ClickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dataSource = ScenarioDataSource(database)
            val scenario = Scenario(Identifier(tempId = 1), "Image click", 600)
            val firstEvent = event(scenario.id, Identifier(tempId = 2), "old.png")
            val scenarioId = requireNotNull(dataSource.addCompleteScenario(
                scenario, listOf(firstEvent), emptyList(),
            ))
            val savedEvent = requireNotNull(dataSource.getCompleteScenario(scenarioId)).events.single()
            val oldCondition = savedEvent.conditions.single()
            assertEquals(oldCondition.id, savedEvent.actions.single().action.clickOnConditionId)

            val savedScenario = scenario.copy(id = Identifier(databaseId = scenarioId))
            val updatedEvent = event(savedScenario.id, Identifier(databaseId = savedEvent.event.id), "new.png")
            var removedPaths = emptyList<String>()
            val didSave = dataSource.updateScenario(savedScenario, listOf(updatedEvent), emptyList()) { paths ->
                assertTrue(database.conditionDao().getConditions(savedEvent.event.id).none { it.id == oldCondition.id })
                removedPaths = paths
            }

            assertTrue(didSave)
            assertEquals(listOf("old.png"), removedPaths)
            val editedEvent = requireNotNull(dataSource.getCompleteScenario(scenarioId)).events.single()
            val replacement = editedEvent.conditions.single()
            assertNotEquals(oldCondition.id, replacement.id)
            assertEquals(replacement.id, editedEvent.actions.single().action.clickOnConditionId)

            dataSource.markAsUsed(scenarioId)
            val content = requireNotNull(dataSource.getScenarioContent(scenarioId))
            assertEquals(1, content.scenario.eventCount)
            assertEquals(1L, content.scenario.stats?.startCount)
            val savedScreenEvent = content.screenEvents.single()
            val savedCondition = savedScreenEvent.conditions.single() as ScreenCondition.Image
            val savedClick = savedScreenEvent.actions.single() as Click
            assertEquals("new.png", savedCondition.path)
            assertEquals(savedCondition.id, savedClick.clickOnConditionId)

            val overview = dataSource.scenarioOverviews().first().single().toDomain()
            assertEquals(savedScenario.name, overview.scenario.name)
            assertEquals(1L, overview.scenario.stats?.startCount)
            assertEquals(1, overview.scenario.eventCount)
            val screenEvent = overview.screenEvents.single()
            assertEquals(editedEvent.event.id, screenEvent.id)
            assertEquals(1, screenEvent.actionCount)
            assertEquals(1, screenEvent.conditionCount)
            assertEquals("new.png", (screenEvent.firstCondition as ScreenCondition.Image).path)
            val candidatePaths = List(1_000) { "missing-$it.png" } + "new.png"
            assertEquals(setOf("new.png"), dataSource.getReferencedImagePaths(candidatePaths))

            dataSource.deleteScenario(savedScenario.id) { paths ->
                assertEquals(listOf("new.png"), paths)
                assertEquals(null, dataSource.getScenarioContent(scenarioId))
                assertTrue(dataSource.getReferencedImagePaths(paths).isEmpty())
            }
        } finally {
            database.close()
        }
    }

    @Test
    fun deletingAnEventCleansItsImageOnlyAfterSavedReferencesAndReadersAreGone() = runTest {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ClickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dataSource = ScenarioDataSource(database)
            val images = mock(BitmapRepository::class.java)
            val imageWrites = ConditionImageWrites()
            val repository = Repository(Dispatchers.IO, dataSource, images, imageWrites)
            val scenario = Scenario(Identifier(tempId = 1), "Original", 600)
            val path = "shared.png"
            val sourceId = requireNotNull(dataSource.addCompleteScenario(
                scenario, listOf(event(scenario.id, Identifier(tempId = 2), path)), emptyList(),
            ))
            val copyId = requireNotNull(dataSource.copyScenario(sourceId, "Copy"))

            val source = requireNotNull(repository.getScenarioContent(sourceId))
            assertTrue(repository.updateScenario(source.scenario, emptyList(), emptyList()))
            verifyNoInteractions(images)
            assertEquals(setOf(path), dataSource.getReferencedImagePaths(listOf(path)))

            val retained = imageWrites.retainForRead(paths = { listOf(path) }) {
                requireNotNull(repository.getScenarioContent(copyId))
            }
            assertTrue(repository.updateScenario(retained.value.scenario, emptyList(), emptyList()))
            assertTrue(dataSource.getReferencedImagePaths(listOf(path)).isEmpty())
            verifyNoInteractions(images)

            repository.discardUnreferencedConditionImages(retained.release())
            verify(images).deleteImageConditionBitmaps(listOf(path))
        } finally {
            database.close()
        }
    }

    @Test
    fun savingADraftAfterDeletionReportsFailureEvenWhenItHasNoEvents() = runTest {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ClickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dataSource = ScenarioDataSource(database)
            val scenario = Scenario(Identifier(tempId = 1), "Original", 600)
            val id = requireNotNull(dataSource.addCompleteScenario(scenario, emptyList(), emptyList()))
            val draft = requireNotNull(dataSource.getScenarioContent(id))

            dataSource.deleteScenario(draft.scenario.id) {}
            var cleanupCalls = 0
            val saved = dataSource.updateScenario(draft.scenario, emptyList(), emptyList()) { cleanupCalls++ }

            assertFalse(saved)
            assertEquals(0, cleanupCalls)
            assertNull(dataSource.getScenarioContent(id))
        } finally {
            database.close()
        }
    }

    @Test
    fun changingTheImageOfAnExistingConditionReportsThePreviousPath() = runTest {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ClickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dataSource = ScenarioDataSource(database)
            val scenario = Scenario(Identifier(tempId = 1), "Original", 600)
            val source = event(scenario.id, Identifier(tempId = 2), "original.png")
            val id = requireNotNull(dataSource.addCompleteScenario(scenario, listOf(source), emptyList()))
            val draft = requireNotNull(dataSource.getScenarioContent(id))
            val savedEvent = draft.screenEvents.single()
            val savedImage = savedEvent.conditions.single() as ScreenCondition.Image
            val updated = savedEvent.copy(conditions = listOf(savedImage.copy(path = "replacement.png")))

            var cleanupCandidates = emptyList<String>()
            assertTrue(dataSource.updateScenario(draft.scenario, listOf(updated), emptyList()) { paths ->
                cleanupCandidates = paths
            })

            assertEquals(listOf("original.png"), cleanupCandidates)
            val condition = requireNotNull(dataSource.getScenarioContent(id)).screenEvents.single().conditions.single()
            assertEquals(savedImage.copy(path = "replacement.png"), condition)
        } finally {
            database.close()
        }
    }

    @Test
    fun replacingATargetEventPreservesTheRetargetedToggle() = runTest {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ClickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dataSource = ScenarioDataSource(database)
            val scenario = Scenario(Identifier(tempId = 1), "Retarget", 600)
            val oldTarget = event(scenario.id, Identifier(tempId = 2), "old.png").copy(name = "Old target")
            val ownerId = Identifier(tempId = 5)
            val actionId = Identifier(tempId = 6)
            val action = ToggleEvent(
                id = actionId, eventId = ownerId, name = "Disable target", priority = 0,
                eventToggles = listOf(EventToggle(
                    id = Identifier(tempId = 7), actionId = actionId, targetEventId = oldTarget.id,
                    toggleType = ToggleEvent.ToggleType.DISABLE,
                )),
            )
            val ownerImage = (oldTarget.conditions.single() as ScreenCondition.Image).copy(
                id = Identifier(tempId = 9), eventId = ownerId, path = "owner.png",
            )
            val owner = oldTarget.copy(
                id = ownerId, name = "Owner", priority = 1, conditions = listOf(ownerImage), actions = listOf(action),
            )
            val scenarioId = requireNotNull(dataSource.addCompleteScenario(scenario, listOf(oldTarget, owner), emptyList()))
            val draft = requireNotNull(dataSource.getScenarioContent(scenarioId))
            val savedOwner = draft.screenEvents.single { it.name == "Owner" }
            val savedAction = savedOwner.actions.single() as ToggleEvent
            val savedToggle = savedAction.eventToggles.single()
            val newTarget = event(draft.scenario.id, Identifier(tempId = 8), "new.png").copy(name = "New target")
            val updatedOwner = savedOwner.copy(actions = listOf(
                savedAction.copy(eventToggles = listOf(savedToggle.copy(targetEventId = newTarget.id))),
            ))

            val didSave = dataSource.updateScenario(draft.scenario, listOf(newTarget, updatedOwner), emptyList()) { paths ->
                assertEquals(listOf("old.png"), paths)
            }

            assertTrue(didSave)
            val savedEvents = requireNotNull(dataSource.getScenarioContent(scenarioId)).screenEvents
            assertEquals(setOf("New target", "Owner"), savedEvents.map { it.name }.toSet())
            val target = savedEvents.single { it.name == "New target" }
            val updatedAction = savedEvents.single { it.name == "Owner" }.actions.single() as ToggleEvent
            assertEquals(savedToggle.copy(targetEventId = target.id), updatedAction.eventToggles.single())
        } finally {
            database.close()
        }
    }

    @Test
    fun savingAnIntentWithoutExtrasRemovesItsPreviousExtras() = runTest {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ClickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dataSource = ScenarioDataSource(database)
            val scenario = Scenario(Identifier(tempId = 1), "Intent extras", 600)
            val event = event(scenario.id, Identifier(tempId = 2), "condition.png")
            val actionId = Identifier(tempId = 4)
            val action = Intent(
                id = actionId, eventId = event.id, name = "Send intent", priority = 0,
                isAdvanced = true, isBroadcast = true, flags = 0,
                intentAction = "io.github.vibhor1102.macrion.TEST",
                extras = listOf(IntentExtra(Identifier(tempId = 5), actionId, "key", "value")),
            )
            val scenarioId = requireNotNull(dataSource.addCompleteScenario(
                scenario, listOf(event.copy(actions = listOf(action))), emptyList(),
            ))
            val draft = requireNotNull(dataSource.getScenarioContent(scenarioId))
            val savedEvent = draft.screenEvents.single()
            val savedAction = savedEvent.actions.single() as Intent
            assertEquals("value", savedAction.extras?.single()?.value)

            val updatedEvent = savedEvent.copy(actions = listOf(savedAction.copy(extras = null)))
            assertTrue(dataSource.updateScenario(draft.scenario, listOf(updatedEvent), emptyList()) {})

            val persisted = requireNotNull(dataSource.getScenarioContent(scenarioId))
            val updatedAction = persisted.screenEvents.single().actions.single() as Intent
            assertEquals(emptyList<IntentExtra<*>>(), updatedAction.extras)
        } finally {
            database.close()
        }
    }

    private fun event(scenarioId: Identifier, eventId: Identifier, imagePath: String): ScreenEvent {
        val condition = ConditionTestsData.getNewImageCondition(eventId = 2, path = imagePath).copy(
            id = Identifier(tempId = 3),
            eventId = eventId,
        )
        val click = Click(
            id = Identifier(tempId = 4),
            eventId = eventId,
            name = "Tap image",
            priority = 0,
            pressDuration = 100,
            positionType = Click.PositionType.ON_DETECTED_CONDITION,
            clickOnConditionId = condition.id,
        )
        return ScreenEvent(
            id = eventId,
            scenarioId = scenarioId,
            name = "Image event",
            conditionOperator = AND,
            actions = listOf(click),
            conditions = listOf(condition),
            priority = 0,
            keepDetecting = false,
            cooldownMs = 0,
        )
    }
}
