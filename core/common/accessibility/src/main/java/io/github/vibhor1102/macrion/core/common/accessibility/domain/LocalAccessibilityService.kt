/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.common.accessibility.domain

import android.content.Intent
import android.content.Context
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario

interface LocalAccessibilityService {

    /** Accessibility windows must use this service's WindowManager token. */
    fun getOverlayContext(): Context

    fun isScenarioRunning(): Boolean
    fun isSmartScreenRecordActive(): Boolean
    fun getSmartScenarioId(): Long?
    fun getDumbScenarioId(): Long?
    fun launchDumbScenario(dumbScenario: DumbScenario): Boolean
    fun launchSmartScenario(resultCode: Int, data: Intent, scenario: Scenario, autoStart: Boolean = false): Boolean
    fun replaceDumbScenario(dumbScenario: DumbScenario)
    fun replaceSmartScenario(resultCode: Int, data: Intent, scenario: Scenario, autoStart: Boolean = false)
    fun replaceSmartScenarioWithCurrentProjection(scenario: Scenario)
    suspend fun detachSmartScenarioForCaptureTransfer(): Boolean = false
    fun completeCaptureTransfer() {}
    fun launchSmartScenarioWithCurrentCapture(scenario: Scenario): Boolean = false
    /** Null means no reusable session; false means busy or failed, and must not trigger a fresh launch. */
    suspend fun selectSmartScenarioFromHome(scenario: Scenario): Boolean? = null
    suspend fun selectDumbScenarioFromHome(scenario: DumbScenario): Boolean? = null
    /** Called only after a fresh projection permission has been granted. */
    suspend fun prepareForNewCapture(): Boolean = true
    fun runCurrentScenario()
    fun stopScenario()
    fun shutdownForAccessibilityLoss()
    fun release()

}
