/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.externallaunch.qstile.domain

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.data.QSTileScenarioInfo
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.data.QsTileConfigDataSource
import io.github.vibhor1102.macrion.feature.externallaunch.qstile.ui.QSTileService
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lightweight writer for persisting the last selected Quick Settings tile scenario without
 * instantiating the Smart/Simple engines or scenario databases owned by [QuickSettingsTileRepository].
 */
@Singleton
class QuickSettingsTileSelectionStore @Inject constructor(
    @ApplicationContext private val context: Context,
    @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
    private val qsTileConfigDataSource: QsTileConfigDataSource,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val pendingSelections = Channel<QSTileScenarioInfo>(Channel.CONFLATED)
    private val writerStarted = AtomicBoolean(false)

    fun rememberScenario(scenarioId: Long, isSmart: Boolean) {
        if (writerStarted.compareAndSet(false, true)) {
            scope.launch {
                for (selection in pendingSelections) {
                    try {
                        qsTileConfigDataSource.putQSTileScenarioInfo(selection)
                        QSTileService.requestTileUpdate(context)
                    } catch (error: Exception) {
                        if (error !is IOException && error !is SecurityException) throw error
                        Log.w(TAG, "Could not save Quick Settings tile selection", error)
                    }
                }
            }
        }
        pendingSelections.trySend(QSTileScenarioInfo(scenarioId, isSmart))
    }
}

private const val TAG = "QuickSettingsTileSelectionStore"
