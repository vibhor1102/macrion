/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.domain

import android.content.Context
import android.database.sqlite.SQLiteException
import android.graphics.Rect
import android.os.Build

import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.bitmaps.MigratedConditionBitmap
import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.database.dao.ConditionDao
import io.github.vibhor1102.macrion.core.database.dao.EventDao
import io.github.vibhor1102.macrion.core.database.dao.ScenarioDao
import io.github.vibhor1102.macrion.core.database.entity.CompleteEventEntity
import io.github.vibhor1102.macrion.core.domain.data.ScenarioDataSource
import io.github.vibhor1102.macrion.core.domain.model.action.ActionTestsData
import io.github.vibhor1102.macrion.core.domain.model.condition.ConditionTestsData
import io.github.vibhor1102.macrion.core.domain.model.event.EventTestsData
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioTestsData

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.Mockito.*
import org.mockito.MockitoAnnotations
import org.mockito.Mockito.`when` as mockWhen

import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Tests for the [Repository]. */
@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class RepositoryTests {

    @Mock private lateinit var mockBitmapManager: BitmapRepository

    @Mock private lateinit var mockDatabase: ClickDatabase
    @Mock private lateinit var mockScenarioDao: ScenarioDao
    @Mock private lateinit var mockEventDao: EventDao
    @Mock private lateinit var mockConditionDao: ConditionDao

    /** Object under tests. */
    private lateinit var repository: Repository
    private lateinit var conditionImageWrites: ConditionImageWrites

    @Before
    fun setUp() {
        MockitoAnnotations.openMocks(this)

        val mockContext = mock(Context::class.java)
        mockWhen(mockContext.filesDir).thenReturn(File(DATA_FILE_DIR))

        mockWhen(mockDatabase.scenarioDao()).thenReturn(mockScenarioDao)
        mockWhen(mockDatabase.eventDao()).thenReturn(mockEventDao)
        mockWhen(mockDatabase.conditionDao()).thenReturn(mockConditionDao)

        val dataSource = ScenarioDataSource(mockDatabase)
        conditionImageWrites = ConditionImageWrites()
        repository = Repository(UnconfinedTestDispatcher(), dataSource, mockBitmapManager, conditionImageWrites)
        clearInvocations(mockScenarioDao, mockEventDao, mockConditionDao)
    }

    @Test
    fun createScenario() = runTest {
        repository.addScenario(ScenarioTestsData.getNewScenario())
        verify(mockScenarioDao).add(ScenarioTestsData.getNewScenarioEntity())
        Unit
    }

    @Test
    fun deleteScenario() = runTest {
        mockWhen(mockScenarioDao.deleteAndGetImagePaths(ScenarioTestsData.SCENARIO_ID)).thenReturn(emptyList())
        repository.deleteScenario(Identifier(databaseId = ScenarioTestsData.SCENARIO_ID))

        verify(mockScenarioDao).deleteAndGetImagePaths(ScenarioTestsData.SCENARIO_ID)
    }

    @Test
    fun deleteScenario_removedConditions() = runTest {
        mockWhen(mockScenarioDao.deleteAndGetImagePaths(ScenarioTestsData.SCENARIO_ID)).thenReturn(listOf("toto", "tutu"))
        mockWhen(mockConditionDao.getReferencedImagePaths(listOf("toto", "tutu"))).thenReturn(setOf("toto"))
        repository.deleteScenario(Identifier(databaseId = ScenarioTestsData.SCENARIO_ID))

        verify(mockBitmapManager).deleteImageConditionBitmaps(listOf("tutu"))
    }

    @Test
    fun discardingCapturesWaitsForPublishedImagesToAcquireTheirRoomReferences() = runTest {
        val importedCapture = "Condition_11.png"
        val discardedCapture = "Condition_22.png"
        val paths = listOf(importedCapture, discardedCapture)

        conditionImageWrites.withLock {
            launch { repository.discardUnreferencedConditionImages(paths) }
            runCurrent()
            verifyNoInteractions(mockConditionDao, mockBitmapManager)

            // Simulate the import committing the row after reusing the first draft image's bytes.
            mockWhen(mockConditionDao.getReferencedImagePaths(paths)).thenReturn(setOf(importedCapture))
        }
        runCurrent()

        verify(mockBitmapManager).deleteImageConditionBitmaps(listOf(discardedCapture))
    }

    @Test
    fun retainedImagesWaitForTheLastReaderAndAreCheckedAgainBeforeDeletion() = runTest {
        val shared = "Condition_11.png"
        val restored = "Condition_22.png"
        val paths = listOf(shared, restored)
        val first = conditionImageWrites.retainForRead(paths = { it }) { paths }
        val second = conditionImageWrites.retainForRead(paths = { it }) { listOf(shared) }
        mockWhen(mockConditionDao.getReferencedImagePaths(paths)).thenReturn(emptySet())

        repository.discardUnreferencedConditionImages(paths)

        verifyNoInteractions(mockBitmapManager)
        mockWhen(mockConditionDao.getReferencedImagePaths(listOf(restored))).thenReturn(setOf(restored))
        val firstRelease = first.release()
        assertEquals(listOf(restored), firstRelease)
        repository.discardUnreferencedConditionImages(firstRelease)
        assertTrue(first.release().isEmpty())
        verifyNoInteractions(mockBitmapManager)

        mockWhen(mockConditionDao.getReferencedImagePaths(listOf(shared))).thenReturn(emptySet())
        repository.discardUnreferencedConditionImages(second.release())
        verify(mockBitmapManager).deleteImageConditionBitmaps(listOf(shared))
    }

    @Test
    fun legacyImageSurvivesAFailedConversionAndRemainsAvailableToReadersAfterRetry() = runTest {
        val path = "Condition_123"
        val dimensions = Rect(1, 2, 11, 22)
        val first = ConditionTestsData.getNewImageConditionEntity(
            id = 4, eventId = 2, path = path, area = dimensions,
        )
        val second = first.copy(id = 5, eventId = 3)
        mockWhen(mockConditionDao.getLegacyImageConditions()).thenReturn(listOf(first, second))
        val newImage = MigratedConditionBitmap("converted.png", wasCreated = true)
        val reusedImage = MigratedConditionBitmap("shared.png", wasCreated = false)
        mockWhen(mockBitmapManager.migrateImageConditionBitmap(path, 10, 20)).thenReturn(newImage, reusedImage, newImage)
        mockWhen(mockConditionDao.getReferencedImagePaths(listOf(path))).thenReturn(emptySet())
        mockWhen(mockConditionDao.getReferencedImagePaths(listOf(newImage.path))).thenReturn(emptySet())
        val retained = conditionImageWrites.retainForRead(paths = { it }) { listOf(path) }
        doThrow(SQLiteException("interrupted write")).doAnswer { Unit }
            .`when`(mockConditionDao).replaceImageConditionPath(path, newImage.path)
        doThrow(SQLiteException("interrupted write"))
            .`when`(mockConditionDao).replaceImageConditionPath(path, reusedImage.path)

        assertFalse(repository.migrateLegacyImageConditions())
        verify(mockBitmapManager).deleteImageConditionBitmaps(listOf(newImage.path))
        assertFalse(repository.migrateLegacyImageConditions())
        verify(mockBitmapManager, never()).deleteImageConditionBitmaps(listOf(reusedImage.path))
        verify(mockConditionDao, never()).getReferencedImagePaths(listOf(path))
        verify(mockBitmapManager, never()).deleteImageConditionBitmaps(listOf(path))

        assertTrue(repository.migrateLegacyImageConditions())

        verify(mockBitmapManager, times(3)).migrateImageConditionBitmap(path, 10, 20)
        verify(mockConditionDao, times(2)).replaceImageConditionPath(path, newImage.path)
        verify(mockBitmapManager, never()).deleteImageConditionBitmaps(listOf(path))

        repository.discardUnreferencedConditionImages(retained.release())
        verify(mockBitmapManager).deleteImageConditionBitmaps(listOf(path))
    }

    @Test
    fun getCompleteImageEventList() = runTest {
        mockWhen(mockEventDao.getCompleteScreenEventsFlow(ScenarioTestsData.SCENARIO_ID)).thenReturn(
            flow {
                emit(listOf(
                    CompleteEventEntity(
                        event = EventTestsData.getNewImageEventEntity(id = EventTestsData.EVENT_ID, scenarioId = EventTestsData.EVENT_SCENARIO_ID),
                        actions = listOf(ActionTestsData.getNewPauseEntity(eventId = EventTestsData.EVENT_ID, priority = 0)),
                        conditions = listOf(ConditionTestsData.getNewImageConditionEntity(eventId = EventTestsData.EVENT_ID))
                    )
                ))
            }
        )

        assertEquals(
            listOf(
                EventTestsData.getNewImageEvent(
                    id = EventTestsData.EVENT_ID,
                    scenarioId = EventTestsData.EVENT_SCENARIO_ID,
                    actions = mutableListOf(ActionTestsData.getNewPause(eventId = EventTestsData.EVENT_ID)),
                    conditions = mutableListOf(ConditionTestsData.getNewImageCondition(eventId = EventTestsData.EVENT_ID))
                ),
            ),
            repository.getScreenEventsFlow(ScenarioTestsData.SCENARIO_ID).first(),
        )
    }

    @Test
    fun getCompleteTriggerEventList() = runTest {
        mockWhen(mockEventDao.getCompleteTriggerEventsFlow(ScenarioTestsData.SCENARIO_ID)).thenReturn(
            flow {
                emit(listOf(
                    CompleteEventEntity(
                        event = EventTestsData.getNewTriggerEventEntity(id = EventTestsData.EVENT_ID, scenarioId = EventTestsData.EVENT_SCENARIO_ID),
                        actions = listOf(ActionTestsData.getNewPauseEntity(eventId = EventTestsData.EVENT_ID, priority = 0)),
                        conditions = listOf(ConditionTestsData.getNewTimerReachedConditionEntity(eventId = EventTestsData.EVENT_ID)),
                    )
                ))
            }
        )

        assertEquals(
            listOf(
                EventTestsData.getNewTriggerEvent(
                    id = EventTestsData.EVENT_ID,
                    scenarioId = EventTestsData.EVENT_SCENARIO_ID,
                    actions = mutableListOf(ActionTestsData.getNewPause(eventId = EventTestsData.EVENT_ID)),
                    conditions = mutableListOf(ConditionTestsData.getNewTimerReachedCondition(eventId = EventTestsData.EVENT_ID)),
                ),
            ),
            repository.getTriggerEventsFlow(ScenarioTestsData.SCENARIO_ID).first(),
        )
    }
}

private const val DATA_FILE_DIR = "/toto/titi"
