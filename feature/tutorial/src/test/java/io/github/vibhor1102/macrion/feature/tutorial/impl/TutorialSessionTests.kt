/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.tutorial.impl

import android.app.Activity
import android.content.Intent
import android.graphics.Point
import android.os.Build
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.tutorial.Tutorial
import io.github.vibhor1102.macrion.feature.tutorial.impl.engine.TutorialEngine
import io.github.vibhor1102.macrion.feature.tutorial.impl.monitoring.MonitoredViewsManagerImpl
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.session.domain.LocalAccessibilityService
import io.github.vibhor1102.macrion.core.session.domain.LocalAccessibilityServiceConnection
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class TutorialSessionTests {
    private val service = mockk<LocalAccessibilityService>(relaxed = true)
    private val serviceFlow = MutableStateFlow<LocalAccessibilityService?>(service)
    private val connection = mockk<LocalAccessibilityServiceConnection> {
        every { localServiceFlow } returns serviceFlow
        every { getLocalService() } answers { serviceFlow.value }
    }
    private val smartRepository = mockk<IRepository>(relaxed = true)
    private val engine = mockk<TutorialEngine>(relaxed = true)
    private val monitoredViews = mockk<MonitoredViewsManagerImpl>(relaxed = true)
    private val tutorial = mockk<Tutorial>()
    private val permissionData = Intent()
    private val savedId = Identifier(databaseId = 42)

    @Test
    fun rejectedLaunchRemovesTheTemporaryScenario() = runTest {
        val repository = repository()
        coEvery { smartRepository.addScenario(any()) } returns savedId.databaseId
        every { service.launchSmartScenario(any(), any(), any(), any()) } returns false

        repository.startTutorial(tutorial, Activity.RESULT_OK, permissionData)
        runCurrent()

        coVerify(exactly = 1) { smartRepository.deleteScenario(savedId) }
        verify(exactly = 0) { engine.startTutorial(any()) }
        verify(exactly = 0) { monitoredViews.setViewMonitoringState(true) }
    }

    @Test
    fun accessibilityDisconnectRemovesTheActiveTutorialScenario() = runTest {
        val repository = repository()
        coEvery { smartRepository.addScenario(any()) } returns savedId.databaseId
        coEvery { smartRepository.deleteScenario(savedId) } coAnswers {
            // ScenarioDataSource.deleteScenario() calls ensureActive() before executing the DB delete.
            currentCoroutineContext().ensureActive()
        }
        every { service.launchSmartScenario(any(), any(), any(), any()) } returns true

        repository.startTutorial(tutorial, Activity.RESULT_OK, permissionData)
        runCurrent()
        serviceFlow.value = null
        runCurrent()

        verify(exactly = 1) { engine.startTutorial(tutorial) }
        verify(exactly = 1) { engine.stopTutorial() }
        verify(exactly = 1) { monitoredViews.setViewMonitoringState(false) }
        verify(exactly = 0) { service.stopScenario() }
        coVerify(exactly = 1) { smartRepository.deleteScenario(savedId) }
    }

    @Test
    fun closingTheTutorialScenarioClearsItsSessionWithoutStoppingAccessibilityAgain() = runTest {
        val repository = repository()
        coEvery { smartRepository.addScenario(any()) } returns savedId.databaseId
        every { service.launchSmartScenario(any(), any(), any(), any()) } returns true

        repository.startTutorial(tutorial, Activity.RESULT_OK, permissionData)
        runCurrent()
        repository.onSmartScenarioClosed(savedId.databaseId + 1)
        runCurrent()

        coVerify(exactly = 0) { smartRepository.deleteScenario(any()) }

        repository.onSmartScenarioClosed(savedId.databaseId)
        repository.onSmartScenarioClosed(savedId.databaseId)
        runCurrent()

        verify(exactly = 1) { engine.stopTutorial() }
        verify(exactly = 1) { monitoredViews.setViewMonitoringState(false) }
        verify(exactly = 0) { service.stopScenario() }
        coVerify(exactly = 1) { smartRepository.deleteScenario(savedId) }
    }

    @Test
    fun disconnectDuringInsertionPreventsLaunchOnTheOldService() = runTest {
        val repository = repository()
        val inserted = CompletableDeferred<Long>()
        coEvery { smartRepository.addScenario(any()) } coAnswers { inserted.await() }

        repository.startTutorial(tutorial, Activity.RESULT_OK, permissionData)
        runCurrent()
        serviceFlow.value = null
        inserted.complete(savedId.databaseId)
        runCurrent()

        verify(exactly = 0) { service.launchSmartScenario(any(), any(), any(), any()) }
        coVerify(exactly = 1) { smartRepository.deleteScenario(savedId) }
    }

    @Test
    fun queuedStartsShareOneTutorialScenarioAndStopOnlyDeletesThatScenario() = runTest {
        val repository = repository()
        val inserted = CompletableDeferred<Long>()
        coEvery { smartRepository.addScenario(any()) } coAnswers { inserted.await() }
        every { service.launchSmartScenario(any(), any(), any(), any()) } returns true
        every { service.getSmartScenarioId() } returns 71L

        repository.startTutorial(tutorial, Activity.RESULT_OK, permissionData)
        repository.startTutorial(tutorial, Activity.RESULT_OK, permissionData)
        repository.stopTutorial()
        runCurrent()
        inserted.complete(savedId.databaseId)
        runCurrent()

        coVerify(exactly = 1) { smartRepository.addScenario(any()) }
        verify(exactly = 1) { engine.startTutorial(tutorial) }
        verify(exactly = 1) { engine.stopTutorial() }
        verify(exactly = 0) { service.stopScenario() }
        coVerify(exactly = 1) { smartRepository.deleteScenario(savedId) }
    }

    private fun TestScope.repository(): TutorialRepositoryImpl {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val display = mockk<DisplayConfigManager> {
            every { readCurrentDisplaySize() } returns Point(1080, 1920)
        }
        return TutorialRepositoryImpl(
            dispatcher, dispatcher, display, connection, smartRepository, engine, monitoredViews, mockk(), mockk(),
        )
    }
}
