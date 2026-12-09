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
package io.github.vibhor1102.macrion.core.session.domain

import android.content.Intent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import kotlinx.coroutines.Job

interface LocalAccessibilityService {

    fun isScenarioRunning(): Boolean
    fun isAdvancedScenarioRunning(): Boolean
    fun isSmartScreenRecordActive(): Boolean
    fun getSmartScenarioId(): Long?
    fun getDumbScenarioId(): Long?
    fun launchDumbScenario(scenarioId: Long): Boolean
    fun launchSmartScenario(resultCode: Int, data: Intent, scenario: Scenario, autoStart: Boolean = false): Boolean
    suspend fun launchAdvancedProject(resultCode: Int, data: Intent, projectId: String): Boolean
    fun replaceDumbScenario(scenarioId: Long)
    fun replaceSmartScenario(resultCode: Int, data: Intent, scenarioId: Long, autoStart: Boolean = false): Job?

    /** Returns true once this session has the requested scenario loaded with its existing capture grant. */
    suspend fun replaceSmartScenarioWithCurrentProjection(scenario: Scenario): Boolean
    fun runCurrentScenario()
    fun stopScenario()

    /** Stops the selected scenario only while this session still owns it. */
    fun stopScenarioIfLoaded(scenarioId: Long, isSmart: Boolean)

    /** Stops the scenario that is loaded after already queued replacements finish. */
    fun stopScenarioAfterPendingChanges()

    fun shutdownForAccessibilityLoss()
    fun release()

}
