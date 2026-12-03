/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.display.recorder

import android.app.Activity.RESULT_OK
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.util.Log
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultCaller
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat


/**
 * Handles the request for MediaProjection.
 * Basically a wrapper over [ActivityResult] API dedicated to the Media Projection request.
 *
 * - First [registerForActivityResult] should be called in the onCreate method of your [ActivityResultCaller].
 * - Then call [showMediaProjectionWarning] to display the projection dialog and define your request results callbacks.
 */
class MediaProjectionRequest {

    private data class Callbacks(
        val onSuccess: (resultCode: Int, data: Intent) -> Unit,
        val onFailure: () -> Unit,
    )

    private lateinit var resultLauncher: ActivityResultLauncher<Intent>
    private var pendingCallbacks: Callbacks? = null

    fun registerForActivityResult(resultCaller: ActivityResultCaller) {
        val contract = ActivityResultContracts.StartActivityForResult()
        resultLauncher = resultCaller.registerForActivityResult(contract, ::onResult)
    }

    fun showMediaProjectionWarning(
        context: Context,
        forceEntireScreen: Boolean,
        onSuccess: (resultCode: Int, data: Intent) -> Unit,
        onFailure: () -> Unit,
        onError: () -> Unit,
        launchRequest: Boolean = true,
    ) {
        // Keep an in-flight Android result with the caller that requested it.
        if (pendingCallbacks != null) return
        val callbacks = Callbacks(onSuccess, onFailure)
        pendingCallbacks = callbacks
        // Rebind a recreated Activity to its pending ActivityResult without launching twice.
        if (!launchRequest) return

        try {
            val projectionManager = ContextCompat
                .getSystemService(context, MediaProjectionManager::class.java)
            if (projectionManager != null) {
                Log.i(TAG, "Requesting MediaProjection")
                resultLauncher.launch(projectionManager.createScreenCaptureIntentCompat(forceEntireScreen))
                return
            }
        } catch (error: Exception) {
            // Some Android devices have no working system consent Activity.
            Log.e(TAG, "Can't start projection permission screen", error)
        }
        if (pendingCallbacks !== callbacks) return
        pendingCallbacks = null
        onError()
    }

    private fun onResult(result: ActivityResult) {
        val callbacks = pendingCallbacks ?: return
        pendingCallbacks = null
        val projectionIntent = result.data
        if (result.resultCode == RESULT_OK && projectionIntent != null) {
            callbacks.onSuccess(result.resultCode, projectionIntent)
        } else {
            callbacks.onFailure()
        }
    }

    private fun MediaProjectionManager.createScreenCaptureIntentCompat(forceEntireScreen: Boolean): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && forceEntireScreen) {
            createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            createScreenCaptureIntent()
        }

}

private const val TAG = "MediaProjectionRequest"
