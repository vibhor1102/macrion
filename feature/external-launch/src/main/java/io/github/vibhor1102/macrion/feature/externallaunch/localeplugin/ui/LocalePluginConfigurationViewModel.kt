/*
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.vibhor1102.macrion.core.common.permissions.PermissionsController
import io.github.vibhor1102.macrion.core.common.permissions.model.PermissionPostNotification
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginConfiguration
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginConfigurationCodec
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
internal class LocalePluginConfigurationViewModel @Inject constructor(
    smartRepository: IRepository,
    dumbRepository: IDumbRepository,
    private val codec: LocalePluginConfigurationCodec,
    val permissionController: PermissionsController,
) : ViewModel() {

    val scenarios: StateFlow<List<LocalePluginScenarioItem>> = combine(
        smartRepository.scenarios,
        dumbRepository.scenarioOverviews,
    ) { smartScenarios, dumbScenarios ->
        (smartScenarios.map { scenario ->
            LocalePluginScenarioItem(scenario.id.databaseId, scenario.name, isSmart = true)
        } + dumbScenarios.map { scenario ->
            LocalePluginScenarioItem(scenario.id.databaseId, scenario.name, isSmart = false)
        }).sortedBy { it.name.lowercase() }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun decodeConfiguration(value: String?): LocalePluginConfiguration? = codec.decode(value)

    fun encodeConfiguration(configuration: LocalePluginConfiguration): String = codec.encode(configuration)

    fun requestFallbackNotificationPermission(
        activity: Context,
        onGranted: () -> Unit,
        resumeExisting: Boolean = false,
    ) {
        permissionController.startPermissionsUiFlow(
            activity = activity,
            permissions = listOf(
                PermissionPostNotification(
                    optional = true,
                    purpose = PermissionPostNotification.Purpose.EXTERNAL_LAUNCH_FALLBACK,
                ),
            ),
            onAllGranted = onGranted,
            resumeExisting = resumeExisting,
        )
    }

    fun clearPendingPermissionFlow() {
        permissionController.clearPendingFlow()
    }

}

internal data class LocalePluginScenarioItem(
    val id: Long,
    val name: String,
    val isSmart: Boolean,
) {
    override fun toString(): String = name
}
