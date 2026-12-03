/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.localservice

import android.content.Intent
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.github.vibhor1102.macrion.core.common.overlays.manager.OverlayManager
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.session.domain.LocalAccessibilityServiceConnection
import io.github.vibhor1102.macrion.feature.externallaunch.domain.ExternalLaunchActionHandler
import javax.inject.Inject

/** Resolve the current accessibility session for each call without keeping the Android service alive. */
internal class LocalServiceExternalActions @Inject constructor(
    private val localServiceConnection: LocalAccessibilityServiceConnection,
    private val overlayManager: OverlayManager,
) : ExternalLaunchActionHandler {
    override fun isRunning(): Boolean = localServiceConnection.isServiceStarted()
    override fun isScenarioRunning(): Boolean =
        localServiceConnection.getLocalService()?.isScenarioRunning() ?: false
    override fun isOverlayHidden(): Boolean = overlayManager.isOverlayStackHidden()
    override fun isScenarioConfigurationOpen(): Boolean =
        overlayManager.hasOverlayAboveRoot()
    override fun getSmartScenarioId(): Long? =
        localServiceConnection.getLocalService()?.getSmartScenarioId()
    override fun getDumbScenarioId(): Long? =
        localServiceConnection.getLocalService()?.getDumbScenarioId()
    override fun launchDumbScenario(dumbScenario: DumbScenario): Boolean =
        localServiceConnection.getLocalService()?.launchDumbScenario(dumbScenario.id.databaseId) == true

    override fun launchSmartScenario(resultCode: Int, data: Intent, scenario: Scenario): Boolean =
        localServiceConnection.getLocalService()?.launchSmartScenario(resultCode, data, scenario) == true

    override fun replaceDumbScenario(dumbScenario: DumbScenario) {
        localServiceConnection.getLocalService()?.replaceDumbScenario(dumbScenario.id.databaseId)
    }
    override fun replaceSmartScenario(resultCode: Int, data: Intent, scenario: Scenario, autoStart: Boolean) =
        localServiceConnection.getLocalService()?.replaceSmartScenario(resultCode, data, scenario, autoStart = autoStart)
    override suspend fun replaceSmartScenarioWithCurrentProjection(scenario: Scenario): Boolean =
        localServiceConnection.getLocalService()?.replaceSmartScenarioWithCurrentProjection(scenario) ?: false
    override fun runCurrentScenario() {
        localServiceConnection.getLocalService()?.runCurrentScenario()
    }
    override fun stopScenarioIfLoaded(scenarioId: Long, isSmart: Boolean) {
        localServiceConnection.getLocalService()?.stopScenarioIfLoaded(scenarioId, isSmart)
    }
    override fun stop() {
        localServiceConnection.getLocalService()?.stopScenarioAfterPendingChanges()
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal interface ExternalLaunchBindings {
    @Binds
    fun bindExternalLaunchActionHandler(actions: LocalServiceExternalActions): ExternalLaunchActionHandler
}
