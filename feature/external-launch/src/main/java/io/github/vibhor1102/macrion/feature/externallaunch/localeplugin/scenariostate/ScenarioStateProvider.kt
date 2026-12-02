/*
 * Copyright (C) 2026 Vibhor Goel
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.scenariostate

import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.Main
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.dumb.domain.DumbRepository
import io.github.vibhor1102.macrion.feature.externallaunch.domain.ExternalLaunchRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class ScenarioStateProvider @Inject constructor(
    @param:Dispatcher(Main) private val mainDispatcher: CoroutineDispatcher,
    @param:Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    private val smartRepository: IRepository,
    private val dumbRepository: DumbRepository,
    private val externalLaunchRepository: ExternalLaunchRepository,
) {
    suspend fun getSnapshot(): ScenarioStateSnapshot {
        val status = withContext(mainDispatcher) { externalLaunchRepository.readScenarioStatus() }
        val scenario = status.scenario ?: return ScenarioStateSnapshot("", status.state)
        val scenarioName = withContext(ioDispatcher) {
            if (scenario.isSmart) smartRepository.getScenario(scenario.id)?.name.orEmpty()
            else dumbRepository.getDumbScenario(scenario.id)?.name.orEmpty()
        }
        return ScenarioStateSnapshot(scenarioName, status.state)
    }
}
