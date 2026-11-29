/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.localservice

import android.content.Intent
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.session.domain.LocalAccessibilityServiceConnection
import io.github.vibhor1102.macrion.feature.externallaunch.domain.ExternalLaunchActionHandler

/** Resolve the current accessibility session for each call without keeping the Android service alive. */
internal class LocalServiceExternalActions(
    private val localServiceConnection: LocalAccessibilityServiceConnection,
    private val overlayManager: OverlayManager,
) : ExternalLaunchActionHandler {
    override fun isRunning(): Boolean = localServiceConnection.isServiceStarted()
    override fun isScenarioRunning(): Boolean =
        localServiceConnection.getLocalService()?.isScenarioRunning() ?: false
    override fun isOverlayVisible(): Boolean = overlayManager.isOverlayStackVisible()
    override fun isOverlayHidden(): Boolean = overlayManager.isOverlayStackHidden()
    override fun isScenarioConfigurationOpen(): Boolean =
        overlayManager.hasOverlayAboveRoot()
    override fun isSmartScreenRecordActive(): Boolean =
        localServiceConnection.getLocalService()?.isSmartScreenRecordActive() ?: false
    override fun getSmartScenarioId(): Long? =
        localServiceConnection.getLocalService()?.getSmartScenarioId()
    override fun getDumbScenarioId(): Long? =
        localServiceConnection.getLocalService()?.getDumbScenarioId()
    override fun launchDumbScenario(dumbScenario: DumbScenario) {
        localServiceConnection.getLocalService()?.launchDumbScenario(dumbScenario)
    }
    override fun launchSmartScenario(resultCode: Int, data: Intent, scenario: Scenario) {
        localServiceConnection.getLocalService()?.launchSmartScenario(resultCode, data, scenario)
    }
    override fun replaceDumbScenario(dumbScenario: DumbScenario) {
        localServiceConnection.getLocalService()?.replaceDumbScenario(dumbScenario)
    }
    override fun replaceSmartScenario(resultCode: Int, data: Intent, scenario: Scenario, autoStart: Boolean) =
        localServiceConnection.getLocalService()?.replaceSmartScenario(resultCode, data, scenario, autoStart = autoStart)
    override fun replaceSmartScenarioWithCurrentProjection(scenario: Scenario) {
        localServiceConnection.getLocalService()?.replaceSmartScenarioWithCurrentProjection(scenario)
    }
    override fun runCurrentScenario() {
        localServiceConnection.getLocalService()?.runCurrentScenario()
    }
    override fun stop() {
        localServiceConnection.getLocalService()?.stopScenario()
    }
}
