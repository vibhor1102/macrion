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
package io.github.vibhor1102.macrion.feature.externallaunch.qstile.ui

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers
import io.github.vibhor1102.macrion.core.base.extensions.startActivityAndCollapseCompat
import io.github.vibhor1102.macrion.feature.externallaunch.domain.ExternalLaunchRepository
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.data.QSTileScenarioInfo
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.domain.QSTileDisplayInfo
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.domain.QuickSettingsTileRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class QSTileService : TileService() {

    internal companion object {

        /**
         * Depending on the device, the tile service might not be started and thus, can't collect the tile info flow.
         * To fix this, call this static method to request an update of the tile to the system, which will start
         * temporarily the service, call [onStartListening] and update the tile before being destroyed right away.
         */
        fun requestTileUpdate(context: Context) {
            Log.d(TAG, "requestTileUpdate")

            try {
                requestListeningState(context, ComponentName(context, QSTileService::class.java))
            } catch (error: RuntimeException) {
                Log.w(TAG, "Android could not refresh the Quick Settings tile", error)
            }
        }
    }

    @Inject internal lateinit var externalLaunchRepository: ExternalLaunchRepository
    @Inject internal lateinit var tileRepository: QuickSettingsTileRepository
    @Inject @Dispatcher(HiltCoroutineDispatchers.Main) internal lateinit var mainDispatcher: CoroutineDispatcher

    private var mainCoroutineScope: CoroutineScope? = null

    private var isListening: Boolean = false

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "onCreate")

        mainCoroutineScope = CoroutineScope(SupervisorJob() + mainDispatcher)

        // On some devices, the service can be long lived (i.e following the normal Android implementation),
        // In that case, we need to collect the flow to receive updates while in this state
        mainCoroutineScope?.launch {
            tileRepository.displayInfo.collect(::updateTile)
        }
    }

    // Called when your app can update your tile.
    override fun onStartListening() {
        Log.d(TAG, "onStartListening")
        isListening = true
        updateTile(tileRepository.displayInfo.value)
    }

    // Called when your app can no longer update your tile.
    override fun onStopListening() {
        Log.d(TAG, "onStopListening")
        isListening = false
    }

    // Called when the user taps on your tile in an active or inactive state.
    override fun onClick() {
        Log.d(TAG, "onClick")
        val tile = tileRepository.displayInfo.value ?: return
        val selection = tile.selection ?: return

        when (tile.tileState) {
            Tile.STATE_ACTIVE ->
                externalLaunchRepository.stopScenarioIfLoaded(selection.id, selection.isSmart)
            Tile.STATE_INACTIVE ->
                startLauncherActivity(selection)
        }
    }

    private fun startLauncherActivity(selection: QSTileScenarioInfo) {
        fun launchIfStillAvailable() {
            if (mainCoroutineScope == null) return
            val currentTile = tileRepository.displayInfo.value ?: return
            if (currentTile.tileState != Tile.STATE_INACTIVE || currentTile.selection != selection) return

            Log.d(TAG, "Requesting Activity for scenario ${selection.id} (smart=${selection.isSmart})")
            startActivityAndCollapseCompat(
                QSTileLauncherActivity.getLaunchIntent(this, selection.id, selection.isSmart)
            )
        }
        // Starting behind the keyguard can stop/restart a permission activity mid-request.
        if (isLocked) unlockAndRun { launchIfStillAvailable() } else launchIfStillAvailable()
    }

    override fun onDestroy() {
        Log.d(TAG, "onDestroy")

        mainCoroutineScope?.cancel()
        mainCoroutineScope = null

        super.onDestroy()
    }

    private fun updateTile(tileDisplayInfo: QSTileDisplayInfo?) {
        if (!isListening || tileDisplayInfo == null) return

        Log.d(TAG, "updateTile with $tileDisplayInfo")
        qsTile?.apply {
            icon = Icon.createWithResource(this@QSTileService, io.github.vibhor1102.macrion.core.ui.R.drawable.ic_click_filled)
            state = tileDisplayInfo.tileState
            label = tileDisplayInfo.tileTitle
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                subtitle = tileDisplayInfo.tileSubTitle
            }

            updateTile()
        }
    }
}

private const val TAG = "QSTileService"
