/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.tutorial.impl.engine.step

import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.common.tutorial.domain.TutorialSubjectController
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.tutorial.step.TutorialStepStartCondition
import io.github.vibhor1102.macrion.feature.tutorial.impl.engine.subject.QuickClickGameEngine
import io.github.vibhor1102.macrion.feature.tutorial.impl.monitoring.MonitoredViewsManagerImpl

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

internal class TutorialStepStartConditionMonitor @Inject constructor(
    @param:Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    private val monitoredViewsManager: MonitoredViewsManagerImpl,
    private val overlayManager: OverlayManager,
) {

    private val coroutineScopeIo: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private var stepConditionMonitoringJob: Job? = null


    fun monitorCondition(
        condition: TutorialStepStartCondition,
        subjectController: TutorialSubjectController,
        onConditionReached: () -> Unit,
    ) = when (condition) {

            is TutorialStepStartCondition.MonitoredViewClicked -> {
                monitoredViewsManager.monitorNextClick(
                    type = condition.type,
                    listener = onConditionReached,
                )
            }

            is TutorialStepStartCondition.MonitoredOverlayDisplayed -> {
                val target = condition.type.name
                // When it is already on top, wait for the user to leave it and come back.
                var awaitingCurrentLeave = overlayManager.getBackStackTop()?.tutorialMonitoringTag() == target
                val monitor = coroutineScopeIo.launch(start = CoroutineStart.LAZY) {
                    overlayManager.backStackTopFlow.first { overlay ->
                        val isTargetOnTop = overlay?.tutorialMonitoringTag() == target
                        if (!isTargetOnTop) awaitingCurrentLeave = false
                        isTargetOnTop && !awaitingCurrentLeave
                    }
                    onConditionReached()
                }
                stepConditionMonitoringJob?.cancel()
                stepConditionMonitoringJob = monitor
                monitor.start()
                Unit
            }

            is TutorialStepStartCondition.MonitoredTextInput -> {
                monitoredViewsManager.monitorText(condition.type, condition.expectedText) {
                    onConditionReached()
                }
            }

            TutorialStepStartCondition.GameLost ->
                (subjectController as? QuickClickGameEngine)?.monitorNextCompletion { isWon ->
                    if (isWon) return@monitorNextCompletion false
                    onConditionReached()
                    true
                }

            TutorialStepStartCondition.GameWon ->
                (subjectController as? QuickClickGameEngine)?.monitorNextCompletion { isWon ->
                    if (!isWon) return@monitorNextCompletion false
                    onConditionReached()
                    true
                }

            TutorialStepStartCondition.Immediate ->
                onConditionReached()

            is TutorialStepStartCondition.MonitoredNumberInput ->
                monitoredViewsManager.monitorNumber(condition.type, condition.expectedNumber) {
                    onConditionReached()
                }
    }

    fun stopMonitoring(condition: TutorialStepStartCondition, subjectController: TutorialSubjectController) {
        when (condition) {
            is TutorialStepStartCondition.MonitoredViewClicked -> {
                monitoredViewsManager.stopNextClickMonitoring(condition.type)
            }

            is TutorialStepStartCondition.MonitoredOverlayDisplayed -> {
                stepConditionMonitoringJob?.cancel()
                stepConditionMonitoringJob = null
            }

            is TutorialStepStartCondition.MonitoredTextInput -> {
                monitoredViewsManager.stopMonitoring(condition.type)
            }

            is TutorialStepStartCondition.MonitoredNumberInput -> {
                monitoredViewsManager.stopMonitoring(condition.type)
            }

            TutorialStepStartCondition.GameLost,
            TutorialStepStartCondition.GameWon -> {
                (subjectController as? QuickClickGameEngine)?.monitorNextCompletion(null)
            }

            TutorialStepStartCondition.Immediate -> Unit
        }
    }

    fun clearMonitoring() {
        stepConditionMonitoringJob?.cancel()
        stepConditionMonitoringJob = null
    }
}