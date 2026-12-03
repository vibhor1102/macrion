/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.core.dumb.data

import android.database.sqlite.SQLiteConstraintException
import android.graphics.Point
import android.os.Build
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbDatabase
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioStatsEntity
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class DumbScenarioTransactionsTests {

    private lateinit var database: DumbDatabase
    private lateinit var dataSource: DumbScenarioDataSource

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            DumbDatabase::class.java,
        ).allowMainThreadQueries().build()
        dataSource = DumbScenarioDataSource(database)
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun createRollsBackScenarioWhenActionInsertFails() = runTest {
        rejectActionInserts()

        expectActionInsertFailure { dataSource.addDumbScenario(newScenario()) }

        assertTrue(dataSource.scenarioOverviews.first().isEmpty())
    }

    @Test
    fun anIgnoredEmptyScenarioInsertDoesNotReportSuccess() = runTest {
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER ignore_simple_insert BEFORE INSERT ON dumb_scenario_table BEGIN SELECT RAISE(IGNORE); END",
        )

        val failure = runCatching {
            dataSource.addDumbScenario(newScenario().copy(dumbActions = emptyList()))
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertTrue(dataSource.scenarioOverviews.first().isEmpty())
    }

    @Test
    fun editRollsBackScenarioFieldsWhenActionInsertFails() = runTest {
        dataSource.addDumbScenario(newScenario())
        val saved = savedScenarios().single()
        rejectActionInserts()

        expectActionInsertFailure {
            dataSource.updateDumbScenario(saved.copy(name = "New name", dumbActions = newScenario().dumbActions))
        }

        assertEquals(saved, dataSource.getDumbScenario(saved.id.databaseId))
    }

    @Test
    fun savingADraftAfterDeletionReportsFailureEvenWhenItHasNoActions() = runTest {
        dataSource.addDumbScenario(newScenario())
        val draft = savedScenarios().single()
        dataSource.deleteDumbScenario(draft.id.databaseId)

        val failure = runCatching {
            dataSource.updateDumbScenario(draft.copy(dumbActions = emptyList()))
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertTrue(dataSource.scenarioOverviews.first().isEmpty())
    }

    @Test
    fun aStaleActionCannotReplaceTheCurrentSavedActions() = runTest {
        val original = newScenario()
        dataSource.addDumbScenario(original)
        val draft = savedScenarios().single()
        val replacement = splitGroup(draft.id, 10L, "New group")
        dataSource.updateDumbScenario(draft.copy(name = "Current", dumbActions = listOf(replacement)))
        val current = checkNotNull(dataSource.getDumbScenario(draft.id.databaseId))

        val failure = runCatching {
            dataSource.updateDumbScenario(draft.copy(name = "Stale"))
        }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertEquals(current, dataSource.getDumbScenario(draft.id.databaseId))
    }

    @Test
    fun copyRollsBackNewScenarioWhenActionInsertFails() = runTest {
        dataSource.addDumbScenario(newScenario())
        val original = savedScenarios().single()
        rejectActionInserts()

        assertNull(dataSource.addDumbScenarioCopy(original.id.databaseId, "Copy"))
        assertEquals(listOf(original), savedScenarios())
    }

    @Test
    fun anIgnoredStrokeInsertRollsBackTheWholeCopy() = runTest {
        val scenario = newScenario()
        dataSource.addDumbScenario(scenario.copy(dumbActions = listOf(splitGroup(scenario.id, 10L, "Multi-touch"))))
        val original = savedScenarios().single()
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER ignore_stroke_insert BEFORE INSERT ON dumb_split_action_item_table
            BEGIN SELECT RAISE(IGNORE); END
            """.trimIndent(),
        )

        assertNull(dataSource.addDumbScenarioCopy(original.id.databaseId, "Copy"))
        assertEquals(listOf(original), savedScenarios())
    }

    @Test
    fun copiedStrokeRowsBelongToTheNewScenario() = runTest {
        val scenario = newScenario()
        dataSource.addDumbScenario(scenario.copy(dumbActions = listOf(splitGroup(scenario.id, 10L, "Multi-touch"))))
        val original = savedScenarios().single()
        val copyId = checkNotNull(dataSource.addDumbScenarioCopy(original.id.databaseId, "Copy"))
        dataSource.deleteDumbScenario(original.id.databaseId)

        assertNull(dataSource.addDumbScenarioCopy(original.id.databaseId, "Another copy"))
        val copy = checkNotNull(dataSource.getDumbScenario(copyId))
        val group = copy.dumbActions.single() as DumbAction.DumbSplitAction
        assertEquals("Copy", copy.name)
        assertEquals(listOf("Multi-touch tap 1", "Multi-touch tap 2"), group.subActions.map { it.name })
        assertTrue(group.isValid())
    }

    @Test
    fun copyAvailabilityCountsOnlyActionsSavedInOtherScenarios() = runTest {
        dataSource.addDumbScenario(newScenario())
        val original = savedScenarios().single()
        val availability = dataSource.observeHasActionsInOtherScenarios(original.id.databaseId)
        assertFalse(availability.first())

        val copyId = checkNotNull(dataSource.addDumbScenarioCopy(original.id.databaseId, "Copy"))
        assertTrue(availability.first())

        dataSource.deleteDumbScenario(copyId)
        assertFalse(availability.first())
    }

    @Test
    fun simpleScenarioRecordRetainsOrdinaryActionsAndMultiTouchStrokes() = runTest {
        val scenario = newScenario()
        val group = splitGroup(scenario.id, 10L, "Multi-touch").copy(priority = 1)
        dataSource.addDumbScenario(scenario.copy(dumbActions = listOf(group) + scenario.dumbActions))
        val saved = savedScenarios().single()
        dataSource.markAsUsed(saved.id.databaseId)

        val snapshot = checkNotNull(
            database.dumbScenarioDao().getScenarioWithActions(saved.id.databaseId),
        ).toSnapshot()
        val restoredId = checkNotNull(dataSource.addDumbScenarioCopy(snapshot))
        val restored = checkNotNull(dataSource.getDumbScenarioFlow(restoredId).first())

        assertEquals(listOf("Pause", "Multi-touch"), saved.dumbActions.map { it.name })
        assertEquals(listOf("Pause", "Multi-touch"), restored.dumbActions.map { it.name })
        assertEquals(listOf("Multi-touch tap 1", "Multi-touch tap 2"),
            (restored.dumbActions.last() as DumbAction.DumbSplitAction).subActions.map { it.name })
        assertEquals(1L, snapshot.stats?.startCount)
        assertEquals(0L, restored.stats?.startCount)
    }

    @Test
    fun restoringAnArchiveReattachesStrokesByActionIdEvenWhenTheGroupOrderDiffers() = runTest {
        val original = newScenario()
        val first = splitGroup(original.id, 10L, "First").copy(priority = 1)
        val second = splitGroup(original.id, 20L, "Second").copy(priority = 2)
        dataSource.addDumbScenario(original.copy(dumbActions = original.dumbActions + listOf(first, second)))
        val saved = savedScenarios().single()
        val snapshot = checkNotNull(
            database.dumbScenarioDao().getScenarioWithActions(saved.id.databaseId),
        ).toSnapshot()
        val archived = snapshot.copy(
            dumbActionsWithSubActions = snapshot.dumbActionsWithSubActions.filter { it.splitItems.isNotEmpty() }.reversed(),
        )

        val restoredId = checkNotNull(dataSource.addDumbScenarioCopy(archived))
        val restored = checkNotNull(dataSource.getDumbScenario(restoredId))

        assertEquals(listOf("Pause", "First", "Second"), restored.dumbActions.map { it.name })
        assertEquals(
            mapOf("First" to listOf("First tap 1", "First tap 2"), "Second" to listOf("Second tap 1", "Second tap 2")),
            restored.dumbActions.filterIsInstance<DumbAction.DumbSplitAction>()
                .associate { group -> group.name to group.subActions.map { it.name } },
        )
    }

    @Test
    fun scenarioNameCanBeReadAfterRenameAndDeletion() = runTest {
        dataSource.addDumbScenario(newScenario())
        val saved = savedScenarios().single()
        val observedName = dataSource.observeScenarioName(saved.id.databaseId)

        assertEquals(saved.name, observedName.first())
        val renamed = saved.copy(name = "Renamed")
        dataSource.updateDumbScenario(renamed)
        assertEquals(renamed.name, observedName.first())

        dataSource.deleteDumbScenario(renamed.id.databaseId)
        assertNull(observedName.first())
    }

    @Test
    fun concurrentUsageUpdatesCountEveryStart() = runTest {
        dataSource.addDumbScenario(newScenario())
        val saved = savedScenarios().single()

        List(12) { async { dataSource.markAsUsed(saved.id.databaseId) } }.awaitAll()

        assertEquals(12L, dataSource.getDumbScenario(saved.id.databaseId)?.stats?.startCount)
    }

    @Test
    fun legacyUsageRowsAreCombinedForDetailsOverviewsAndBackupSnapshots() = runTest {
        dataSource.addDumbScenario(newScenario())
        val scenarioId = savedScenarios().single().id.databaseId
        val dao = database.dumbScenarioDao()
        dao.addScenarioStats(DumbScenarioStatsEntity(0, scenarioId, lastStartTimestampMs = 100, startCount = 2))
        dao.addScenarioStats(DumbScenarioStatsEntity(0, scenarioId, lastStartTimestampMs = 200, startCount = 3))

        val detailStats = checkNotNull(dataSource.getDumbScenario(scenarioId)?.stats)
        val overview = dataSource.scenarioOverviews.first().single()
        val snapshot = checkNotNull(dao.getScenarioWithActions(scenarioId)).toSnapshot()
        assertEquals(5L, detailStats.startCount)
        assertEquals(200L, detailStats.lastStartTimestampMs)
        assertEquals(detailStats, overview.stats)
        assertEquals(5L, snapshot.stats?.startCount)
        assertEquals(200L, snapshot.stats?.lastStartTimestampMs)

        dataSource.markAsUsed(scenarioId)

        val updated = checkNotNull(dao.getScenarioWithActions(scenarioId))
        assertEquals(2, updated.usage.size)
        assertEquals(6L, updated.toSnapshot().stats?.startCount)
        assertEquals(6L, dataSource.scenarioOverviews.first().single().stats.startCount)
    }

    @Test
    fun splitActionsWithEqualPriorityKeepTheirOwnChildren() = runTest {
        val scenario = newScenario()
        val first = splitGroup(scenario.id, 10L, "First")
        val second = splitGroup(scenario.id, 20L, "Second")
        dataSource.addDumbScenario(scenario.copy(dumbActions = listOf(first, second)))

        val saved = savedScenarios().single()
        val groups = saved.dumbActions.filterIsInstance<DumbAction.DumbSplitAction>().associateBy { it.name }
        assertEquals(
            mapOf("First" to listOf("First tap 1", "First tap 2"), "Second" to listOf("Second tap 1", "Second tap 2")),
            groups.mapValues { (_, group) -> group.subActions.map { it.name } },
        )

        val editedGroups = groups.values.reversed().map { group ->
            val children = group.subActions.filterIsInstance<DumbAction.DumbClick>()
            group.copy(subActions = children.reversed().map { it.copy(name = "${it.name} edited") })
        }
        dataSource.updateDumbScenario(saved.copy(dumbActions = editedGroups))

        val updated = checkNotNull(dataSource.getDumbScenario(saved.id.databaseId))
        val updatedGroups = updated.dumbActions.filterIsInstance<DumbAction.DumbSplitAction>().associateBy { it.name }
        assertEquals(
            editedGroups.associate { group -> group.id to group.subActions.map { it.id to it.name } },
            updatedGroups.values.associate { group -> group.id to group.subActions.map { it.id to it.name } },
        )
    }

    @Test
    fun actionsAvailableToCopyIncludeMultiTouchStrokes() = runTest {
        val source = newScenario()
        dataSource.addDumbScenario(source.copy(dumbActions = listOf(splitGroup(source.id, 10L, "Multi-touch"))))
        dataSource.addDumbScenario(newScenario().copy(name = "Target scenario"))
        val target = savedScenarios().single { it.name == "Target scenario" }

        val action = dataSource.getAllDumbActionsExcept(target.id.databaseId).first().single()
        val group = action as DumbAction.DumbSplitAction

        assertEquals(listOf("Multi-touch tap 1", "Multi-touch tap 2"), group.subActions.map { it.name })
        assertTrue(group.isValid())
    }

    @Test
    fun overviewsKeepActionCountsSeparateFromMultiTouchStrokesAndStats() = runTest {
        val source = newScenario()
        val group = splitGroup(source.id, temporaryId = 3, name = "Multi-touch")
        val click = (group.subActions.first() as DumbAction.DumbClick).copy(id = Identifier(tempId = 6))
        dataSource.addDumbScenario(source.copy(
            name = "Zebra",
            dumbActions = source.dumbActions + listOf(group, click),
            repeatCount = 3,
            maxDurationMin = 5,
        ))
        dataSource.addDumbScenario(source.copy(name = "Empty", dumbActions = emptyList()))

        val initial = dataSource.scenarioOverviews.first()
        assertEquals(listOf("Empty", "Zebra"), initial.map { it.name })
        val empty = initial.first()
        assertEquals(0, empty.actionCount)
        assertEquals(0, empty.pauseCount)
        val overview = initial.last()
        assertEquals(3, overview.actionCount)
        assertEquals(1, overview.clickCount)
        assertEquals(0, overview.swipeCount)
        assertEquals(1, overview.pauseCount)
        assertEquals(3, overview.repeatCount)
        assertEquals(5, overview.maxDurationMin)
        assertEquals("Zebra", dataSource.getScenarioName(overview.id.databaseId))

        dataSource.markAsUsed(overview.id.databaseId)
        val used = dataSource.scenarioOverviews.first().last()
        assertEquals(1L, used.stats.startCount)
        assertTrue(used.stats.lastStartTimestampMs > 0)
        assertEquals(3, used.actionCount)
        assertEquals(2, savedScenarios().last().dumbActions.filterIsInstance<DumbAction.DumbSplitAction>().single().subActions.size)
    }

    private suspend fun savedScenarios(): List<DumbScenario> =
        dataSource.scenarioOverviews.first().map { checkNotNull(dataSource.getDumbScenario(it.id.databaseId)) }

    private fun splitGroup(scenarioId: Identifier, temporaryId: Long, name: String) =
        DumbAction.DumbSplitAction(
            id = Identifier(tempId = temporaryId),
            scenarioId = scenarioId,
            name = name,
            subActions = (1..2).map { index ->
                DumbAction.DumbClick(
                    id = Identifier(tempId = temporaryId + index),
                    scenarioId = scenarioId,
                    name = "$name tap $index",
                    repeatCount = 1,
                    isRepeatInfinite = false,
                    repeatDelayMs = 0,
                    position = Point(index, index),
                    pressDurationMs = 100,
                )
            },
        )

    private fun newScenario(): DumbScenario {
        val scenarioId = Identifier(tempId = 1)
        return DumbScenario(
            id = scenarioId,
            name = "Test scenario",
            dumbActions = listOf(DumbAction.DumbPause(Identifier(tempId = 2), scenarioId, "Pause", 0, 250)),
            repeatCount = 1,
            isRepeatInfinite = false,
            maxDurationMin = 1,
            isDurationInfinite = false,
            randomize = false,
        )
    }

    private fun rejectActionInserts() {
        database.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER reject_action_insert BEFORE INSERT ON dumb_action_table
            BEGIN SELECT RAISE(ABORT, 'Test action insert failure'); END
            """.trimIndent(),
        )
    }

    private suspend fun expectActionInsertFailure(save: suspend () -> Unit) {
        try {
            save()
            fail("Expected action insertion to fail")
        } catch (error: SQLiteConstraintException) {
            assertTrue(error.message.orEmpty().contains("Test action insert failure"))
        }
    }
}
