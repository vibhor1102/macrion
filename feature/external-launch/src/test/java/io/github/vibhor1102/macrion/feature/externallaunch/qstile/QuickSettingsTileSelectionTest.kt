/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.externallaunch.qstile

import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.dumb.domain.DumbRepository
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.domain.QuickSettingsTileRepository
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.data.QSTileScenarioInfo
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.data.QsTileConfigDataSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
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
    private val simpleRepository = mockk<DumbRepository>()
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
        val latest = QSTileScenarioInfo(3, false)
        coEvery { dataSource.putQSTileScenarioInfo(first) } throws IOException("Unable to save")
        coEvery { dataSource.putQSTileScenarioInfo(latest) } returns mockk()
        val repository = repository()

        repository.rememberScenario(first.id, first.isSmart)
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
    fun aPreferenceReadFailureClearsTheTileUntilReadingRecovers() = runTest {
        val selected = QSTileScenarioInfo(5, isSmart = true)
        var failRead = true
        val interruptFirstRead = CompletableDeferred<Unit>()
        every { smartRepository.observeScenarioName(selected.id) } returns flowOf("Smart")
        every { dataSource.getQSTileScenarioInfo() } returns flow {
            emit(selected)
            if (failRead) {
                interruptFirstRead.await()
                failRead = false
                throw IOException("Unable to read selection")
            }
        }
        val repository = repository()
        runCurrent()
        assertEquals(Tile.STATE_INACTIVE, repository.displayInfo.value?.tileState)
        assertEquals(selected, repository.displayInfo.value?.selection)

        interruptFirstRead.complete(Unit)
        runCurrent()
        assertEquals(Tile.STATE_UNAVAILABLE, repository.displayInfo.value?.tileState)
        assertEquals(null, repository.displayInfo.value?.selection)

        advanceTimeBy(5_001)
        assertEquals(Tile.STATE_INACTIVE, repository.displayInfo.value?.tileState)
        assertEquals(selected, repository.displayInfo.value?.selection)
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
