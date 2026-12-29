/*
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.ui

import android.app.Activity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.vibhor1102.macrion.core.common.permissions.ui.PermissionsHost
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.feature.externallaunch.R
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginConfiguration
import io.github.vibhor1102.macrion.core.common.actions.external.LocalePluginProtocol
import io.github.vibhor1102.macrion.feature.externallaunch.localeplugin.domain.LocalePluginOperation
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class LocalePluginConfigurationActivity : ComponentActivity() {

    private val viewModel: LocalePluginConfigurationViewModel by viewModels()
    private var scenarios by mutableStateOf(emptyList<LocalePluginScenarioItem>())
    private var selectedScenario: LocalePluginScenarioItem? by mutableStateOf(null)
    private var restoredConfiguration: LocalePluginConfiguration? = null
    private var hasAppliedRestore = false
    private var savedSelectedScenarioId: Long? = null
    private var savedSelectedScenarioIsSmart: Boolean? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action != LocalePluginProtocol.ACTION_EDIT_SETTING) {
            finish()
            return
        }

        if (savedInstanceState != null) {
            hasAppliedRestore = savedInstanceState.getBoolean(STATE_HAS_APPLIED_RESTORE, false)
            if (savedInstanceState.containsKey(STATE_SELECTED_SCENARIO_ID) &&
                savedInstanceState.containsKey(STATE_SELECTED_SCENARIO_IS_SMART)
            ) {
                savedSelectedScenarioId = savedInstanceState.getLong(STATE_SELECTED_SCENARIO_ID)
                savedSelectedScenarioIsSmart = savedInstanceState.getBoolean(STATE_SELECTED_SCENARIO_IS_SMART)
            }
        }
        restoredConfiguration = viewModel.decodeConfiguration(LocalePluginProtocol.readConfigurationJson(intent))
        if (savedInstanceState != null &&
            viewModel.permissionController.uiState.value is io.github.vibhor1102.macrion.core.common.permissions.PermissionUiState.Request
        ) {
            // Rebind any in-flight permission request callbacks to the recreated Activity.
            viewModel.requestFallbackNotificationPermission(this, ::saveConfiguration, resumeExisting = true)
        }
        setContent {
            MacrionTheme {
                LocalePluginConfigurationScreen(
                    scenarios = scenarios,
                    selectedScenario = selectedScenario,
                    restoredScenarioWasDeleted = restoredConfiguration?.operation == LocalePluginOperation.LAUNCH &&
                        restoredConfiguration?.scenarioId != null && selectedScenario == null,
                    onScenarioSelected = { selectedScenario = it },
                    onCancel = {
                        setResult(Activity.RESULT_CANCELED)
                        finish()
                    },
                    onSave = {
                        viewModel.requestFallbackNotificationPermission(this, ::saveConfiguration)
                    },
                )
                PermissionsHost(viewModel.permissionController)
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.scenarios.collect(::updateScenarios)
            }
        }
    }

    private fun updateScenarios(scenarios: List<LocalePluginScenarioItem>) {
        this.scenarios = scenarios
        if (!hasAppliedRestore) {
            hasAppliedRestore = true
            restoredConfiguration?.let { restored ->
                selectedScenario = scenarios.find {
                    it.id == restored.scenarioId && it.isSmart == restored.isSmart
                }
            }
            if (restoredConfiguration == null) selectedScenario = scenarios.firstOrNull()
        } else {
            val savedId = savedSelectedScenarioId
            val savedIsSmart = savedSelectedScenarioIsSmart
            if (savedId != null && savedIsSmart != null) {
                if (scenarios.isNotEmpty()) {
                    selectedScenario = scenarios.find { it.id == savedId && it.isSmart == savedIsSmart }
                    savedSelectedScenarioId = null
                    savedSelectedScenarioIsSmart = null
                }
            } else {
                selectedScenario = selectedScenario?.let { selected ->
                    scenarios.find { it.id == selected.id && it.isSmart == selected.isSmart }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_HAS_APPLIED_RESTORE, hasAppliedRestore)
        val id = selectedScenario?.id ?: savedSelectedScenarioId
        val isSmart = selectedScenario?.isSmart ?: savedSelectedScenarioIsSmart
        if (id != null && isSmart != null) {
            outState.putLong(STATE_SELECTED_SCENARIO_ID, id)
            outState.putBoolean(STATE_SELECTED_SCENARIO_IS_SMART, isSmart)
        }
    }

    override fun onDestroy() {
        if (isFinishing) viewModel.clearPendingPermissionFlow()
        super.onDestroy()
    }

    private fun saveConfiguration() {
        if (selectedScenario != null) finishSavingConfiguration()
    }

    private fun finishSavingConfiguration() {
        val scenario = selectedScenario ?: return
        val configuration = LocalePluginConfiguration(
            operation = LocalePluginOperation.LAUNCH,
            scenarioId = scenario.id,
            isSmart = scenario.isSmart,
        )
        val blurb = getString(
            R.string.locale_plugin_blurb_launch,
            scenario.name,
            getString(
                if (scenario.isSmart) R.string.locale_plugin_type_smart else R.string.locale_plugin_type_dumb
            ),
        )
        setResult(
            Activity.RESULT_OK,
            LocalePluginProtocol.createResult(viewModel.encodeConfiguration(configuration), blurb),
        )
        finish()
    }

    private companion object {
        const val STATE_HAS_APPLIED_RESTORE = "has_applied_restore"
        const val STATE_SELECTED_SCENARIO_ID = "selected_scenario_id"
        const val STATE_SELECTED_SCENARIO_IS_SMART = "selected_scenario_is_smart"
    }
}
