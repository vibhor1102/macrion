/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.dumb.engine

import android.util.Log

import io.github.vibhor1102.macrion.core.base.Dumpable
import io.github.vibhor1102.macrion.core.base.PlaybackPreview
import io.github.vibhor1102.macrion.core.base.addDumpTabulationLvl
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.base.extensions.retryFailedRead
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.minutes

import java.io.PrintWriter
import javax.inject.Inject
import javax.inject.Singleton

@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class DumbEngine @Inject constructor(
    private val dumbRepository: IDumbRepository,
    private val dumbActionExecutor: DumbActionExecutor,
    private val settingsRepository: SettingsRepository,
    @param:Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
): Dumpable {

    /** Coroutine scope for the dumb scenario processing. */
    private var processingScope: CoroutineScope? = null
    private val logProcessingFailure = CoroutineExceptionHandler { _, error ->
        Log.e(TAG, "Simple scenario work failed", error)
    }
    private var startJob: Job? = null
    private var executionGeneration = 0L
    /** Job for the scenario auto stop. */
    private var timeoutJob: Job? = null
    /** Job for the scenario execution. */
    private var executionJob: Job? = null
    /** Completion listener on dumb actions tries.*/
    private var onTryCompletedListener: (() -> Unit)? = null

    private val dumbScenarioDbId: MutableStateFlow<Long?> = MutableStateFlow(null)
    val loadedScenarioId: StateFlow<Long?> = dumbScenarioDbId
    val canStartScenario: Flow<Boolean> = dumbScenarioDbId.flatMapLatest { dbId ->
        if (dbId == null) return@flatMapLatest flowOf(false)

        flow { emitAll(dumbRepository.getDumbScenarioFlow(dbId)) }
            .map { it?.isValid() }
            .retryFailedRead { error -> Log.w(TAG, "Could not observe Simple scenario $dbId", error) }
            .flowOn(ioDispatcher)
            .map { it == true }
            .onStart { emit(false) }
    }.distinctUntilChanged()

    fun isInitialized(): Boolean = dumbScenarioDbId.value != null

    private val _isRunning: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning

    @Synchronized
    fun init(scenarioId: Long) {
        release()
        dumbActionExecutor.setUnblockWorkaround(settingsRepository.isInputBlockWorkaroundEnabled())
        val scope = CoroutineScope(ioDispatcher + SupervisorJob() + logProcessingFailure)
        processingScope = scope
        dumbScenarioDbId.value = scenarioId
        scope.launch {
            dumbRepository.markAsUsed(Identifier(databaseId = scenarioId))
        }
    }

    @Synchronized
    fun startDumbScenario() {
        if (_isRunning.value) return
        val scope = processingScope ?: return
        val dbId = dumbScenarioDbId.value ?: return
        val generation = ++executionGeneration
        val loading = scope.launch(start = CoroutineStart.LAZY) {
            var started = false
            try {
                val scenario = dumbRepository.getDumbScenario(dbId)
                val completed = synchronized(this@DumbEngine) {
                    if (generation == executionGeneration && scenario != null) {
                        startJob = null
                        val listener = startEngineLocked(scenario, generation)
                        started = true
                        listener
                    } else null
                }
                completed?.invoke()
            } finally {
                if (!started) stopIfCurrent(generation)
            }
        }
        // Observers can pause synchronously when loading is published as playback.
        startJob = loading
        _isRunning.value = true
        loading.start()
    }

    fun tryDumbAction(dumbAction: DumbAction, completionListener: () -> Unit): PlaybackPreview? {
        val (preview, completed) = synchronized(this) {
            if (_isRunning.value || processingScope == null) return null
            if (dumbAction.scenarioId.databaseId != dumbScenarioDbId.value) return null
            Log.i(TAG, "Trying dumb action: $dumbAction")
            onTryCompletedListener = completionListener
            val generation = ++executionGeneration
            val listener = startEngineLocked(dumbAction.toDumbScenarioTry(), generation)
            PlaybackPreview { stopIfCurrent(generation) } to listener
        }
        completed?.invoke()
        return preview
    }

    fun stopDumbScenario() {
        val completed = synchronized(this) { stopLocked() }
        completed?.invoke()
    }

    fun release() {
        val (scope, completed) = synchronized(this) {
            val currentScope = processingScope
            processingScope = null
            dumbScenarioDbId.value = null
            currentScope to stopLocked()
        }
        scope?.cancel()
        completed?.invoke()
    }

    private fun stopLocked(): (() -> Unit)? {
        ++executionGeneration
        val loading = startJob
        val timeout = timeoutJob
        val execution = executionJob
        val listener = onTryCompletedListener
        startJob = null
        timeoutJob = null
        executionJob = null
        onTryCompletedListener = null
        loading?.cancel()
        timeout?.cancel()
        execution?.cancel()
        // An observer can start a new run as soon as the engine becomes idle.
        _isRunning.value = false
        return listener
    }

    /** Called under this engine's monitor; returns any displaced completion listener to invoke unlocked. */
    private fun startEngineLocked(scenario: DumbScenario, generation: Long): (() -> Unit)? {
        val scope = processingScope
        if (scope == null || scenario.dumbActions.isEmpty()) {
            return stopLocked()
        }
        Log.d(TAG, "startDumbScenario ${scenario.id} with ${scenario.dumbActions.size} actions")
        val timeout = if (scenario.isDurationInfinite) null else scope.launch(start = CoroutineStart.LAZY) {
            delay(scenario.maxDurationMin.minutes)
            stopIfCurrent(generation)
        }
        val execution = scope.launch(start = CoroutineStart.LAZY) {
            try {
                scenario.repeat {
                    scenario.dumbActions.forEach { action ->
                        dumbActionExecutor.executeDumbAction(action, scenario.randomize)
                    }
                    dumbActionExecutor.onScenarioLoopFinished()
                }
            } finally {
                stopIfCurrent(generation)
            }
        }
        timeoutJob = timeout
        executionJob = execution
        _isRunning.value = true
        timeout?.start()
        execution.start()
        return null
    }

    private fun stopIfCurrent(generation: Long): Boolean {
        val completed = synchronized(this) {
            if (generation != executionGeneration) return false
            stopLocked()
        }
        completed?.invoke()
        return true
    }

    override fun dump(writer: PrintWriter, prefix: CharSequence) {
        val contentPrefix = prefix.addDumpTabulationLvl()

        writer.apply {
            append(prefix).println("* DumbEngine:")

            append(contentPrefix)
                .append("- scenarioId=${dumbScenarioDbId.value}; ")
                .append("isRunning=${isRunning.value}; ")
                .println()
        }
    }
}

private const val TAG = "DumbEngine"
