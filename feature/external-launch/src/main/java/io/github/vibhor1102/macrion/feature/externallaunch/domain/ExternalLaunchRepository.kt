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
package io.github.vibhor1102.macrion.feature.externallaunch.domain

import android.content.Context
import android.content.Intent
import android.service.quicksettings.Tile
import android.util.Log

import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.DumbRepository
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.dumb.engine.DumbEngine
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.feature.externallaunch.R
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginContract
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.scenariostate.ScenarioState
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.scenariostate.ScenarioStatePluginContract
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.data.QSTileScenarioInfo
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.data.QsTileConfigDataSource
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.domain.QSTileDisplayInfo
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.ui.QSTileService

import dagger.hilt.android.qualifiers.ApplicationContext

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class ExternalLaunchRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    @param:Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    private val dumbRepository: DumbRepository,
    private val dumbEngine: DumbEngine,
    private val smartRepository: IRepository,
    private val smartProcessingRepository: SmartProcessingRepository,
    private val qsTileConfigDataSource: QsTileConfigDataSource,
) {

    private val coroutineScopeIo: CoroutineScope =
        CoroutineScope(SupervisorJob() + ioDispatcher)

    private val pendingTileSelections = Channel<QSTileScenarioInfo>(Channel.CONFLATED)

    @Volatile private var actionHandler: ExternalLaunchActionHandler? = null
    private var lastPublishedScenarioStatus: PublishedScenarioStatus? = null

    private val tileDisplayInfo: Flow<QSTileDisplayInfo> = qsTileConfigDataSource.getQSTileScenarioInfo()
        .flatMapLatest { scenarioInfo ->
            scenarioInfo ?: return@flatMapLatest flowOf(context.getTileDisplayInfo(false, null, null, null))

            if (scenarioInfo.isSmart) {
                combine(smartRepository.getScenarioFlow(scenarioInfo.id), smartProcessingRepository.scenarioId) { scenario, runningId ->
                    context.getTileDisplayInfo(
                        isSmart = true,
                        runningId = runningId?.databaseId,
                        scenarioId = scenario?.id?.databaseId,
                        scenarioName = scenario?.name,
                    )
                }
            } else {
                combine(dumbRepository.getDumbScenarioFlow(scenarioInfo.id), dumbEngine.dumbScenario) { scenario, runningScenario ->
                    context.getTileDisplayInfo(
                        isSmart = false,
                        runningId = runningScenario?.getDatabaseId(),
                        scenarioId = scenario?.id?.databaseId,
                        scenarioName = scenario?.name,
                    )
                }
            }
        }

    internal val qsTileDisplayInfo: StateFlow<QSTileDisplayInfo?> = tileDisplayInfo
        .distinctUntilChanged()
        .stateIn(coroutineScopeIo, SharingStarted.Eagerly, null)

    init {
        // A newer selection can arrive while the previous value is still being written to disk.
        coroutineScopeIo.launch {
            for (selection in pendingTileSelections) {
                try {
                    qsTileConfigDataSource.putQSTileScenarioInfo(selection)
                } catch (error: IOException) {
                    Log.w(TAG, "Could not save Quick Settings tile selection", error)
                }
            }
        }
        qsTileDisplayInfo
            .onEach { QSTileService.requestTileUpdate(context) }
            .launchIn(coroutineScopeIo)
    }

    fun setTileScenario(scenarioId: Long, isSmart: Boolean) {
        pendingTileSelections.trySend(QSTileScenarioInfo(scenarioId, isSmart))
    }

    fun setActionHandler(actionHandler: ExternalLaunchActionHandler) {
        this.actionHandler = actionHandler
    }

    /** Ask every active Locale/Tasker host to query the current scenario condition again. */
    @Synchronized
    fun notifyScenarioStateChanged() {
        val status = readScenarioStatus()
        if (status == lastPublishedScenarioStatus) return
        Log.d(TAG, "Scenario status changed: $lastPublishedScenarioStatus -> $status; requesting requery")
        lastPublishedScenarioStatus = status

        context.sendBroadcast(
            LocalePluginContract.createRequestQueryIntent(
                ScenarioStatePluginContract.CONFIGURATION_ACTIVITY_CLASS_NAME,
            ),
        )
    }

    internal fun readScenarioStatus(): PublishedScenarioStatus {
        val handler = actionHandler
        val smartId = handler?.getSmartScenarioId()
        val scenario = if (smartId != null) {
            OpenScenario(smartId, isSmart = true)
        } else {
            handler?.getDumbScenarioId()?.let { OpenScenario(it, isSmart = false) }
        }
        return PublishedScenarioStatus(
            scenario = scenario,
            state = ScenarioState.from(
                isScenarioOpen = scenario != null,
                isRunning = handler?.isScenarioRunning() == true,
                isOverlayHidden = handler?.isOverlayHidden() == true,
                isSettingsOpen = handler?.isScenarioConfigurationOpen() == true,
            ),
        )
    }

    internal fun isAccessibilityServiceStarted(): Boolean =
        actionHandler?.isRunning() ?: false

    internal fun isOverlayVisible(): Boolean =
        actionHandler?.isOverlayVisible() ?: false

    /** True while the user is editing the currently loaded scenario. */
    internal fun isScenarioConfigurationOpen(): Boolean =
        actionHandler?.isScenarioConfigurationOpen() ?: false

    internal fun isSmartScreenRecordActive(): Boolean =
        actionHandler?.isSmartScreenRecordActive() ?: false

    internal fun getSmartScenarioId(): Long? =
        actionHandler?.getSmartScenarioId()

    internal fun getDumbScenarioId(): Long? =
        actionHandler?.getDumbScenarioId()

    internal fun isDumbScenarioLoaded(scenarioId: Long): Boolean =
        actionHandler?.let { it.isRunning() && it.getDumbScenarioId() == scenarioId } ?: false

    internal fun launchDumbScenario(scenario: DumbScenario) =
        actionHandler?.launchDumbScenario(scenario)

    internal fun launchSmartScenario(resultCode: Int, data: Intent, scenario: Scenario) =
        actionHandler?.launchSmartScenario(resultCode, data, scenario)

    internal fun replaceDumbScenario(scenario: DumbScenario) =
        actionHandler?.replaceDumbScenario(scenario)

    internal fun replaceSmartScenario(resultCode: Int, data: Intent, scenario: Scenario, autoStart: Boolean = false): Job? =
        actionHandler?.replaceSmartScenario(resultCode, data, scenario, autoStart = autoStart)

    internal fun replaceSmartScenarioWithCurrentProjection(scenario: Scenario) =
        actionHandler?.replaceSmartScenarioWithCurrentProjection(scenario)

    internal fun runCurrentScenario() =
        actionHandler?.runCurrentScenario()

    internal fun stopScenarios() =
        actionHandler?.stop()

    private fun Context.getTileDisplayInfo(isSmart: Boolean, runningId: Long?, scenarioId: Long?, scenarioName: String?): QSTileDisplayInfo {
        val state = when {
            scenarioId == null || scenarioName == null -> Tile.STATE_UNAVAILABLE
            runningId == null -> Tile.STATE_INACTIVE
            scenarioId == runningId -> Tile.STATE_ACTIVE
            else -> Tile.STATE_UNAVAILABLE
        }

        return QSTileDisplayInfo(
            tileState = state,
            tileTitle = getString(
                when (state) {
                    Tile.STATE_INACTIVE -> R.string.tile_label_launch_scenario
                    Tile.STATE_ACTIVE -> R.string.tile_label_stop_scenario
                    else -> R.string.tile_label_launch_scenario
                }
            ),
            tileSubTitle =
                if (state == Tile.STATE_UNAVAILABLE) getString(R.string.tile_subtext_unavailable)
                else scenarioName,
            scenarioId = scenarioId,
            isSmart = isSmart,
        )
    }
}

internal data class OpenScenario(val id: Long, val isSmart: Boolean)

internal data class PublishedScenarioStatus(
    val scenario: OpenScenario?,
    val state: ScenarioState,
)

private const val TAG = "ExternalLaunchRepository"

