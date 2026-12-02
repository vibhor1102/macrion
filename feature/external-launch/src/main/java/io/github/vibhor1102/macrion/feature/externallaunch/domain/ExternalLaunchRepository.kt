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
import android.util.Log
import androidx.annotation.MainThread

import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginContract
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.scenariostate.ScenarioState
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.scenariostate.ScenarioStatePluginContract

import dagger.hilt.android.qualifiers.ApplicationContext

import kotlinx.coroutines.Job

import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ExternalLaunchRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    @Volatile private var actionHandler: ExternalLaunchActionHandler? = null
    private var lastPublishedScenarioStatus: PublishedScenarioStatus? = null

    fun setActionHandler(actionHandler: ExternalLaunchActionHandler) {
        this.actionHandler = actionHandler
    }

    /** Ask every active Locale/Tasker host to query the current scenario condition again. */
    @MainThread
    @Synchronized
    fun notifyScenarioStateChanged() {
        val status = readScenarioStatus()
        if (status == lastPublishedScenarioStatus) return
        Log.d(TAG, "Scenario status changed: $lastPublishedScenarioStatus -> $status; requesting requery")
        try {
            context.sendBroadcast(
                LocalePluginContract.createRequestQueryIntent(
                    ScenarioStatePluginContract.CONFIGURATION_ACTIVITY_CLASS_NAME,
                ),
            )
            lastPublishedScenarioStatus = status
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not request a Tasker scenario state query", error)
        }
    }

    @MainThread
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

    internal suspend fun replaceSmartScenarioWithCurrentProjection(scenario: Scenario): Boolean =
        actionHandler?.replaceSmartScenarioWithCurrentProjection(scenario) ?: false

    internal fun runCurrentScenario() =
        actionHandler?.runCurrentScenario()

    internal fun stopScenarios() =
        actionHandler?.stop()
}

internal data class OpenScenario(val id: Long, val isSmart: Boolean)

internal data class PublishedScenarioStatus(
    val scenario: OpenScenario?,
    val state: ScenarioState,
)

private const val TAG = "ExternalLaunchRepository"
