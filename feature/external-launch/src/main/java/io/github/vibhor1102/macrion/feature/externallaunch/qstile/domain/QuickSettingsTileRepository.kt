/*
 * Copyright (C) 2024 Kevin Buzeau
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.feature.externallaunch.qstile.domain

import android.content.Context
import android.service.quicksettings.Tile
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.feature.externallaunch.R
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.data.QSTileScenarioInfo
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.data.QsTileConfigDataSource
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.ui.QSTileService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Remembers the last loaded scenario and derives the Quick Settings controls from both engines. */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class QuickSettingsTileRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    dumbRepository: IDumbRepository,
    dumbEngine: DumbEngine,
    smartRepository: IRepository,
    smartProcessingRepository: SmartProcessingRepository,
    private val qsTileConfigDataSource: QsTileConfigDataSource,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val pendingTileSelections = Channel<QSTileScenarioInfo>(Channel.CONFLATED)

    private val selectedScenario = qsTileConfigDataSource.getQSTileScenarioInfo()
        .flatMapLatest { selection ->
            if (selection == null) return@flatMapLatest flowOf(null)

            flow {
                // While waiting for the new name, the previous scenario is no longer actionable.
                emit(null)
                val names = if (selection.isSmart) {
                    smartRepository.observeScenarioName(selection.id)
                } else {
                    dumbRepository.observeScenarioName(selection.id)
                }
                emitAll(names.map { name -> name?.let { SelectedScenario(selection, it) } })
            }.retryWhen { error, attempt ->
                if (error !is Exception || error is CancellationException) return@retryWhen false
                if (attempt == 0L) Log.w(TAG, "Could not read the Quick Settings scenario ${selection.id}", error)
                emit(null)
                delay(NAME_READ_RETRY_MS)
                true
            }
        }

    internal val displayInfo: StateFlow<QSTileDisplayInfo?> = combine(
        selectedScenario,
        smartProcessingRepository.scenarioId,
        dumbEngine.loadedScenarioId,
    ) { selection, smartId, simpleId ->
        val activeScenario = smartId?.let { QSTileScenarioInfo(it.databaseId, isSmart = true) }
            ?: simpleId?.let { QSTileScenarioInfo(it, isSmart = false) }
        tileDisplayInfo(selection, activeScenario)
    }.stateIn(scope, SharingStarted.Eagerly, null)

    init {
        // A newer selection can arrive while the previous value is still being written to disk.
        scope.launch {
            for (selection in pendingTileSelections) {
                try {
                    qsTileConfigDataSource.putQSTileScenarioInfo(selection)
                } catch (error: IOException) {
                    Log.w(TAG, "Could not save Quick Settings tile selection", error)
                }
            }
        }
        displayInfo.onEach { QSTileService.requestTileUpdate(context) }.launchIn(scope)
    }

    fun rememberScenario(scenarioId: Long, isSmart: Boolean) {
        pendingTileSelections.trySend(QSTileScenarioInfo(scenarioId, isSmart))
    }

    private fun tileDisplayInfo(
        selection: SelectedScenario?,
        activeScenario: QSTileScenarioInfo?,
    ): QSTileDisplayInfo {
        val state = when {
            selection == null -> Tile.STATE_UNAVAILABLE
            activeScenario == null -> Tile.STATE_INACTIVE
            activeScenario == selection.info -> Tile.STATE_ACTIVE
            else -> Tile.STATE_UNAVAILABLE
        }

        return QSTileDisplayInfo(
            tileState = state,
            tileTitle = context.getString(
                if (state == Tile.STATE_ACTIVE) R.string.tile_label_stop_scenario
                else R.string.tile_label_launch_scenario
            ),
            tileSubTitle = if (state == Tile.STATE_UNAVAILABLE) context.getString(R.string.tile_subtext_unavailable)
                else selection?.name,
            selection = selection?.info,
        )
    }

    private data class SelectedScenario(val info: QSTileScenarioInfo, val name: String)
}

internal const val NAME_READ_RETRY_MS = 5_000L
private const val TAG = "QuickSettingsTileRepository"
