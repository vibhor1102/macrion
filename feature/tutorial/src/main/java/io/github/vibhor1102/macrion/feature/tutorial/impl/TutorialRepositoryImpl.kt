/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.tutorial.impl

import android.content.Intent
import android.util.Log

import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.Main
import io.github.vibhor1102.macrion.core.base.identifier.DATABASE_ID_INSERTION
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.session.domain.LocalAccessibilityService
import io.github.vibhor1102.macrion.core.session.domain.LocalAccessibilityServiceConnection
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialRepository
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialSubjectController
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.tutorial.Tutorial
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.Tip
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.state.TutorialState
import io.github.vibhor1102.macrion.feature.tutorial.impl.data.TipsStateDataSource
import io.github.vibhor1102.macrion.feature.tutorial.impl.data.TutorialCompletionStateDataSource
import io.github.vibhor1102.macrion.feature.tutorial.impl.engine.TutorialEngine
import io.github.vibhor1102.macrion.feature.tutorial.impl.monitoring.MonitoredViewsManagerImpl

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.floor
import kotlin.math.max

@Singleton
internal class TutorialRepositoryImpl @Inject constructor(
    @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    @Dispatcher(Main) mainDispatcher: CoroutineDispatcher,
    private val displayConfigManager: DisplayConfigManager,
    private val accessibilityServiceConnection: LocalAccessibilityServiceConnection,
    private val smartRepository: IRepository,
    private val tutorialEngine: TutorialEngine,
    private val monitoredViewsManager: MonitoredViewsManagerImpl,
    private val tutorialTipsStateDataSource: TipsStateDataSource,
    private val tutorialCompletionStateDataSource: TutorialCompletionStateDataSource,
) : TutorialRepository {

    private data class Session(val service: LocalAccessibilityService, val scenarioId: Identifier)

    private val ioScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val sessionScope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val sessionMutex = Mutex()
    private var session: Session? = null
    private var serviceDisconnectJob: Job? = null

    private fun startServiceDisconnectObserver() {
        serviceDisconnectJob?.cancel()
        serviceDisconnectJob = accessibilityServiceConnection.localServiceFlow.onEach {
            sessionMutex.withLock {
                val active = session ?: return@withLock
                if (accessibilityServiceConnection.getLocalService() !== active.service) finish(active, stopService = false)
            }
        }.launchIn(sessionScope)
    }

    override val tutorialsCompletionState: Flow<Map<String, Boolean>>
        get() = tutorialCompletionStateDataSource.getTutorialsCompletionState()

    override val tutorialSubjectController: StateFlow<TutorialSubjectController?>
        get() = tutorialEngine.tutorialSubjectController

    override val tutorialState: StateFlow<TutorialState>
        get() = tutorialEngine.tutorialState


    override fun startTutorial(tutorial: Tutorial, mpResultCode: Int, mpData: Intent) {
        sessionScope.launch {
            sessionMutex.withLock {
                if (session != null) return@withLock
                val service = accessibilityServiceConnection.getLocalService()
                if (service == null) {
                    Log.e(TAG, "Cannot start the tutorial without accessibility")
                    return@withLock
                }

                val draft = Scenario(
                    id = Identifier(databaseId = DATABASE_ID_INSERTION, tempId = 0L),
                    name = "Tutorial",
                    detectionQuality = getDefaultDetectionQuality(),
                    randomize = false,
                )
                val scenarioId = try {
                    Identifier(databaseId = smartRepository.addScenario(draft))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.e(TAG, "Could not create the tutorial scenario", error)
                    return@withLock
                }
                val active = Session(service, scenarioId)
                var accepted = false
                try {
                    if (accessibilityServiceConnection.getLocalService() !== service) return@withLock
                    accepted = service.launchSmartScenario(mpResultCode, mpData, draft.copy(id = scenarioId))
                    if (!accepted) return@withLock

                    session = active
                    startServiceDisconnectObserver()
                    monitoredViewsManager.setViewMonitoringState(true)
                    tutorialEngine.startTutorial(tutorial)
                } catch (cancelled: CancellationException) {
                    if (accepted) finish(active, stopService = true)
                    throw cancelled
                } catch (error: Exception) {
                    Log.e(TAG, "Could not start the tutorial", error)
                    if (accepted) finish(active, stopService = true)
                } finally {
                    if (!accepted) deleteTemporaryScenario(scenarioId)
                }
            }
        }
    }

    override fun stopTutorial() {
        sessionScope.launch {
            sessionMutex.withLock {
                session?.let { finish(it, stopService = true) }
            }
        }
    }

    override fun onSmartScenarioClosed(scenarioId: Long) {
        sessionScope.launch {
            sessionMutex.withLock {
                val active = session ?: return@withLock
                if (active.scenarioId.databaseId == scenarioId) finish(active, stopService = false)
            }
        }
    }

    private suspend fun finish(active: Session, stopService: Boolean) {
        session = null
        val observerToCancel = serviceDisconnectJob
        serviceDisconnectJob = null
        try {
            monitoredViewsManager.setViewMonitoringState(false)
            tutorialEngine.stopTutorial()
            if (stopService && accessibilityServiceConnection.getLocalService() === active.service) {
                val smartId = active.service.getSmartScenarioId()
                if (active.service.getDumbScenarioId() == null && (smartId == null || smartId == active.scenarioId.databaseId)) {
                    active.service.stopScenario()
                }
            }
        } finally {
            try {
                deleteTemporaryScenario(active.scenarioId)
            } finally {
                observerToCancel?.cancel()
            }
        }
    }

    private suspend fun deleteTemporaryScenario(scenarioId: Identifier) {
        try {
            smartRepository.deleteScenario(scenarioId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e(TAG, "Could not remove the temporary tutorial scenario", error)
        }
    }

    override fun isTutorialStarted(): Boolean =
        tutorialState.value is TutorialState.Started

    override fun nextTutorialStep() {
        tutorialEngine.nextStep()
    }

    override fun skipToLastTutorialStep() {
        tutorialEngine.skipTutorial()
    }

    override fun shouldShowTip(tip: Tip): Flow<Boolean> =
        tutorialTipsStateDataSource.getTipsDontShowAgainValue(tip)
            .combine(tutorialState) { dontShowAgain, state ->
                !dontShowAgain && state is TutorialState.Stopped
            }

    override fun dontShowTipAgain(tip: Tip) {
        ioScope.launch {
            tutorialTipsStateDataSource.setTipsDontShowAgain(tip)
        }
    }

    private fun getDefaultDetectionQuality(): Int {
        val displaySize = displayConfigManager.readCurrentDisplaySize()
        val biggestScreenSideSize: Int = max(displaySize.x, displaySize.y)

        return max(400, floor(biggestScreenSideSize / 2.05).toInt())
    }
}

private const val TAG = "TutorialRepositoryImpl"
