/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.externallaunch.qstile

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import io.github.vibhor1102.macrion.feature.externallaunch.domain.ExternalLaunchRepository
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.data.QSTileScenarioInfo
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.data.QsTileConfigDataSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class QuickSettingsTileSelectionTest {
    private val dataSource = mockk<QsTileConfigDataSource> {
        every { getQSTileScenarioInfo() } returns emptyFlow()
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

        repository.setTileScenario(first.id, first.isSmart)
        runCurrent()
        repository.setTileScenario(skipped.id, skipped.isSmart)
        repository.setTileScenario(latest.id, latest.isSmart)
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

        repository.setTileScenario(first.id, first.isSmart)
        runCurrent()
        repository.setTileScenario(latest.id, latest.isSmart)
        runCurrent()

        coVerify(exactly = 1) { dataSource.putQSTileScenarioInfo(latest) }
    }

    private fun TestScope.repository() = ExternalLaunchRepository(
        context = ApplicationProvider.getApplicationContext<Context>(),
        ioDispatcher = StandardTestDispatcher(testScheduler),
        dumbRepository = mockk(),
        dumbEngine = mockk(),
        smartRepository = mockk(),
        smartProcessingRepository = mockk(),
        qsTileConfigDataSource = dataSource,
    )
}
