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
package io.github.vibhor1102.macrion.feature.externallaunch.qstile.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels

import io.github.vibhor1102.macrion.core.common.permissions.ui.PermissionsHost
import io.github.vibhor1102.macrion.core.display.recorder.MediaProjectionRequest
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.ui.errors.createNoMediaProjectionDialog
import io.github.vibhor1102.macrion.feature.externallaunch.R

import dagger.hilt.android.AndroidEntryPoint
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import io.github.vibhor1102.macrion.core.ui.R as UiR

@AndroidEntryPoint
class QSTileLauncherActivity : ComponentActivity() {

    companion object {

        private const val EXTRA_SCENARIO_ID =
            "io.github.vibhor1102.macrion.feature.externallaunch.qstile.ui.EXTRA_SCENARIO_ID"
        private const val EXTRA_IS_SMART_SCENARIO =
            "io.github.vibhor1102.macrion.feature.externallaunch.qstile.ui.EXTRA_IS_SMART_SCENARIO"

        fun getLaunchIntent(context: Context, scenarioId: Long, isSmartScenario: Boolean): Intent =
            Intent(context, QSTileLauncherActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                // Android compares intent data when finding a PendingIntent. Extras are ignored.
                .setData(Uri.Builder()
                    .scheme("macrion")
                    .authority("quick-settings")
                    .appendPath(if (isSmartScenario) "smart" else "simple")
                    .appendPath(scenarioId.toString())
                    .build())
                .putExtra(EXTRA_SCENARIO_ID, scenarioId)
                .putExtra(EXTRA_IS_SMART_SCENARIO, isSmartScenario)
    }

    private val viewModel: QSTileLauncherViewModel by viewModels()

    /** The result launcher for the projection permission dialog. */
    private val mediaProjectionRequest: MediaProjectionRequest = MediaProjectionRequest()
    private var projectionRequested = false
    private var isRecreated = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isRecreated = savedInstanceState != null
        projectionRequested = savedInstanceState?.getBoolean("projectionRequested") == true
        setContent {
            MacrionTheme {
                PermissionsHost(viewModel.permissionController)
            }
        }

        val scenarioId = intent?.getLongExtra(EXTRA_SCENARIO_ID, -1)
        val isSmartScenario = intent?.getBooleanExtra(EXTRA_IS_SMART_SCENARIO, false)
        if (scenarioId == null || scenarioId == -1L || isSmartScenario == null) {
            Log.e(TAG, "Invalid start parameter, finish activity")
            finish()
            return
        }

        Log.i(TAG, "Received Quick Settings launch for scenario $scenarioId (smart=$isSmartScenario)")
        if (isSmartScenario) onCreateSmartScenarioLauncher(scenarioId)
        else onCreateDumbScenarioLauncher(scenarioId)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("projectionRequested", projectionRequested)
        super.onSaveInstanceState(outState)
    }

    private fun onCreateDumbScenarioLauncher(scenarioId: Long) {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                viewModel.simpleLaunch.filterNotNull().collect { request ->
                    handleLaunchResult(viewModel.launchSimpleScenario(request))
                }
            }
        }

        if (viewModel.simpleLaunch.value != null) return

        viewModel.startPermissionFlowIfNeeded(
            activity = this,
            resumeExisting = isRecreated,
            onMandatoryDenied = ::finish,
            onAllGranted = { viewModel.storeSimpleLaunch(scenarioId) },
        )
    }

    private fun onCreateSmartScenarioLauncher(scenarioId: Long) {
        mediaProjectionRequest.registerForActivityResult(this)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                viewModel.projectionGrant.filterNotNull().collect { grant ->
                    handleLaunchResult(viewModel.launchGrantedScenario(grant))
                }
            }
        }

        if (viewModel.projectionGrant.value != null) return
        if (projectionRequested) {
            showMediaProjectionWarning(scenarioId, launchRequest = false)
            return
        }

        viewModel.startPermissionFlowIfNeeded(
            activity = this,
            resumeExisting = isRecreated,
            onMandatoryDenied = ::finish,
            onAllGranted = { showMediaProjectionWarning(scenarioId) },
        )
    }

    /** Show the media projection start warning. */
    private fun showMediaProjectionWarning(scenarioId: Long, launchRequest: Boolean = true) {
        Log.i(TAG, "All permissions are granted, request media projection")
        projectionRequested = true

        mediaProjectionRequest.showMediaProjectionWarning(
            context = this,
            forceEntireScreen = viewModel.isEntireScreenCaptureForced(),
            onSuccess = { resultCode, data -> viewModel.storeProjectionGrant(resultCode, data, scenarioId) },
            onFailure = { showScreenSharingNotStartedToast() },
            onError = { projectionRequested = false; showUnsupportedDeviceDialog() },
            launchRequest = launchRequest,
        )
    }

    private fun handleLaunchResult(result: TileLaunchResult) {
        when (result) {
            TileLaunchResult.Accepted -> finish()
            TileLaunchResult.Failed -> {
                Toast.makeText(this, UiR.string.toast_scenario_launch_failed, Toast.LENGTH_SHORT).show()
                finish()
            }
            TileLaunchResult.Superseded -> Unit
        }
    }

    private fun showScreenSharingNotStartedToast() {
        Toast.makeText(this, UiR.string.toast_screen_sharing_not_started, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun showUnsupportedDeviceDialog() {
        createNoMediaProjectionDialog { finish() }.show()
    }
}

private const val TAG = "QSTileLauncherActivity"
