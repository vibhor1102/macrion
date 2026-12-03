/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.externallaunch.qstile

import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.data.QSTileScenarioInfo
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.data.QsTileConfigDataSource
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.domain.QuickSettingsTileRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class QuickSettingsTileSelectionTest {
    private val selection = MutableStateFlow<QSTileScenarioInfo?>(null)
    private val simpleId = MutableStateFlow<Long?>(null)
    private val smartId = MutableStateFlow<Identifier?>(null)
    private val simpleRepository = mockk<IDumbRepository>()
    private val smartRepository = mockk<IRepository>()

    private val dataSource = mockk<QsTileConfigDataSource> {
        every { getQSTileScenarioInfo() } returns selection
    }

    @Test
    fun aSlowWriteCannotOverwriteTheLatestSelection() = runTest {
        val first = QSTileScenarioInfo(1, true)
        val skipped = QSTileScenarioInfo(2, true)
        val latest = QSTileScenarioInfo(3, false)
        val finishFirstWrite = CompletableDeferred<Unit>()
        coEvery { dataSource.putQSTileScenarioInfo(first) } coAnswers {
            finishFirstWrite.await()
            mockk()
        }
        coEvery { dataSource.putQSTileScenarioInfo(latest) } returns mockk()
        val repository = repository()

        repository.rememberScenario(first.id, first.isSmart)
        runCurrent()
        repository.rememberScenario(skipped.id, skipped.isSmart)
        repository.rememberScenario(latest.id, latest.isSmart)
        runCurrent()

        coVerify(exactly = 1) { dataSource.putQSTileScenarioInfo(first) }
        coVerify(exactly = 0) { dataSource.putQSTileScenarioInfo(latest) }
        finishFirstWrite.complete(Unit)
        runCurrent()

        coVerify(exactly = 0) { dataSource.putQSTileScenarioInfo(skipped) }
        coVerify(exactly = 1) { dataSource.putQSTileScenarioInfo(latest) }
    }

    @Test
    fun aFailedWriteDoesNotDiscardAFollowingSelection() = runTest {
        val first = QSTileScenarioInfo(1, true)
        val denied = QSTileScenarioInfo(2, true)
        val latest = QSTileScenarioInfo(3, false)
        coEvery { dataSource.putQSTileScenarioInfo(first) } throws IOException("Unable to save")
        coEvery { dataSource.putQSTileScenarioInfo(denied) } throws SecurityException("Storage access denied")
        coEvery { dataSource.putQSTileScenarioInfo(latest) } returns mockk()
        val repository = repository()

        repository.rememberScenario(first.id, first.isSmart)
        runCurrent()
        repository.rememberScenario(denied.id, denied.isSmart)
        runCurrent()
        repository.rememberScenario(latest.id, latest.isSmart)
        runCurrent()

        coVerify(exactly = 1) { dataSource.putQSTileScenarioInfo(latest) }
    }

    @Test
    fun aLoadedSmartScenarioPreventsLaunchingASelectedSimpleScenarioWithTheSameId() = runTest {
        val selected = QSTileScenarioInfo(5, isSmart = false)
        every { simpleRepository.observeScenarioName(selected.id) } returns flowOf("Simple")
        selection.value = selected
        val repository = repository()
        runCurrent()
        assertEquals(Tile.STATE_INACTIVE, repository.displayInfo.value?.tileState)

        smartId.value = Identifier(databaseId = selected.id)
        runCurrent()
        assertEquals(Tile.STATE_UNAVAILABLE, repository.displayInfo.value?.tileState)

        smartId.value = null
        simpleId.value = selected.id
        runCurrent()
        assertEquals(Tile.STATE_ACTIVE, repository.displayInfo.value?.tileState)
        assertEquals(selected, repository.displayInfo.value?.selection)
    }

    @Test
    fun aLoadedSimpleScenarioPreventsLaunchingASelectedSmartScenario() = runTest {
        val selected = QSTileScenarioInfo(5, isSmart = true)
        val id = Identifier(databaseId = selected.id)
        every { smartRepository.observeScenarioName(selected.id) } returns flowOf("Smart")
        selection.value = selected
        simpleId.value = 7
        val repository = repository()
        runCurrent()
        assertEquals(Tile.STATE_UNAVAILABLE, repository.displayInfo.value?.tileState)

        simpleId.value = null
        runCurrent()
        assertEquals(Tile.STATE_INACTIVE, repository.displayInfo.value?.tileState)

        smartId.value = id
        runCurrent()
        assertEquals(Tile.STATE_ACTIVE, repository.displayInfo.value?.tileState)
    }

    @Test
    fun changingSelectionsWithdrawsTheOldActionWhileTheNewNameIsLoading() = runTest {
        val original = QSTileScenarioInfo(1, isSmart = false)
        val replacement = QSTileScenarioInfo(2, isSmart = true)
        val name = CompletableDeferred<String>()
        every { simpleRepository.observeScenarioName(original.id) } returns flowOf("Original")
        every { smartRepository.observeScenarioName(replacement.id) } returns flow { emit(name.await()) }
        selection.value = original
        val repository = repository()
        runCurrent()
        assertEquals(original, repository.displayInfo.value?.selection)

        selection.value = replacement
        runCurrent()
        assertEquals(Tile.STATE_UNAVAILABLE, repository.displayInfo.value?.tileState)
        assertEquals(null, repository.displayInfo.value?.selection)

        name.complete("Replacement")
        runCurrent()
        assertEquals(replacement, repository.displayInfo.value?.selection)
        assertEquals("Replacement", repository.displayInfo.value?.tileSubTitle)
    }

    @Test
    fun changingSelectionCancelsTheFailedNameReadRetry() = runTest {
        val missing = QSTileScenarioInfo(1, isSmart = false)
        val available = QSTileScenarioInfo(2, isSmart = true)
        every { simpleRepository.observeScenarioName(missing.id) } returns flow { error("Test name read failure") }
        every { smartRepository.observeScenarioName(available.id) } returns flowOf("Available")
        selection.value = missing
        val repository = repository()
        runCurrent()
        assertEquals(Tile.STATE_UNAVAILABLE, repository.displayInfo.value?.tileState)

        selection.value = available
        runCurrent()
        assertEquals(Tile.STATE_INACTIVE, repository.displayInfo.value?.tileState)
        assertEquals(available, repository.displayInfo.value?.selection)

        advanceTimeBy(5_000L)
        runCurrent()
        verify(exactly = 1) { simpleRepository.observeScenarioName(missing.id) }
        assertEquals(available, repository.displayInfo.value?.selection)
    }

    @Test
    fun theTileWithdrawsItsActionAndRecoversAfterAnInterruptedNameRead() = runTest {
        val selected = QSTileScenarioInfo(5, isSmart = false)
        val failCurrentRead = CompletableDeferred<Unit>()
        every { simpleRepository.observeScenarioName(selected.id) } returnsMany listOf(
            flow {
                emit("Original")
                failCurrentRead.await()
                throw IOException("Temporary name read failure")
            },
            flowOf("Renamed"),
        )
        selection.value = selected
        val repository = repository()
        runCurrent()
        assertEquals("Original", repository.displayInfo.value?.tileSubTitle)

        failCurrentRead.complete(Unit)
        runCurrent()
        assertEquals(Tile.STATE_UNAVAILABLE, repository.displayInfo.value?.tileState)
        assertEquals(null, repository.displayInfo.value?.selection)
        verify(exactly = 1) { simpleRepository.observeScenarioName(selected.id) }

        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(Tile.STATE_INACTIVE, repository.displayInfo.value?.tileState)
        assertEquals(selected, repository.displayInfo.value?.selection)
        assertEquals("Renamed", repository.displayInfo.value?.tileSubTitle)
    }

    @Test
    fun aRenamedOrDeletedScenarioUpdatesTheTile() = runTest {
        val selected = QSTileScenarioInfo(5, isSmart = false)
        val names = MutableStateFlow<String?>("Simple")
        every { simpleRepository.observeScenarioName(selected.id) } returns names
        selection.value = selected
        val repository = repository()
        runCurrent()
        assertEquals("Simple", repository.displayInfo.value?.tileSubTitle)

        names.value = "Renamed"
        runCurrent()
        assertEquals("Renamed", repository.displayInfo.value?.tileSubTitle)

        names.value = null
        runCurrent()
        assertEquals(Tile.STATE_UNAVAILABLE, repository.displayInfo.value?.tileState)
        assertEquals(null, repository.displayInfo.value?.selection)
    }

    private fun TestScope.repository() = QuickSettingsTileRepository(
        context = ApplicationProvider.getApplicationContext<Context>(),
        ioDispatcher = StandardTestDispatcher(testScheduler),
        dumbRepository = simpleRepository,
        dumbEngine = mockk { every { loadedScenarioId } returns simpleId },
        smartRepository = smartRepository,
        smartProcessingRepository = mockk { every { scenarioId } returns smartId },
        qsTileConfigDataSource = dataSource,
    )
}
