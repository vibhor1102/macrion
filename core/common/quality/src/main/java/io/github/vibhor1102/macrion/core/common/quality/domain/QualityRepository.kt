/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.common.quality.domain

import android.content.Context
import android.util.Log
import io.github.vibhor1102.macrion.core.common.quality.BuildConfig
import io.github.vibhor1102.macrion.core.common.quality.data.INVALID_TIME
import io.github.vibhor1102.macrion.core.common.quality.data.QualityMetrics
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.core.base.Dumpable
import io.github.vibhor1102.macrion.core.base.addDumpTabulationLvl
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.base.dumpWithTimeout

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

import java.io.PrintWriter
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class QualityRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val qualityMetricsMonitor: QualityMetricsMonitor,
    @Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
) : Dumpable {

    private companion object {
        const val TAG = "QualityManager"
        val TS_DIALOG_DISPLAY_AT_LOSS_COUNT = listOf(1, 3, 7)
    }

    private val coroutineScopeIo: CoroutineScope =
        CoroutineScope(SupervisorJob() + ioDispatcher)

    /** Tells if the troubleshooting dialog has already been displayed for this user session. */
    private val troubleshootingMutex = Mutex()
    private var isTroubleshootingDialogDisplayed: Boolean = false

    /** The quality at the start of the application session. */
    private val startingQuality: Flow<Quality> = qualityMetricsMonitor.startingQualityMetrics
        .map { metrics -> metrics.toQuality() }

    /** The quality of the current application session. */
    private val _quality: MutableStateFlow<Quality> = MutableStateFlow(Quality.Unknown)
    val quality: StateFlow<Quality> = _quality

    private var backToHighJob: Job? = null

    private val debugQuality: MutableStateFlow<Quality?> =
        MutableStateFlow(null)
    private var debugReceiver: DebugQualityReceiver? = null

    init {
        monitorQuality(startingQuality, debugQuality, _quality).launchIn(coroutineScopeIo)

        if (BuildConfig.DEBUG) {
            debugReceiver = DebugQualityReceiver { quality ->
                debugQuality.value = quality
            }.apply { register(context) }
        }
    }

    /** Reserve a troubleshooting prompt once per app session when its loss threshold is met. */
    suspend fun shouldShowTroubleshooting(): Boolean = troubleshootingMutex.withLock {
        if (quality.value != Quality.ExternalIssue || isTroubleshootingDialogDisplayed) return@withLock false

        withContext(ioDispatcher) {
            val metrics = qualityMetricsMonitor.currentQualityMetrics.first()
            val lossThreshold = TS_DIALOG_DISPLAY_AT_LOSS_COUNT.getOrNull(metrics.troubleshootingDisplayCount.coerceAtLeast(0))
            if (lossThreshold == null || metrics.accessibilityLossCount < lossThreshold) return@withContext false

            Log.i(TAG, "Starting troubleshooting dialog, " +
                    "lossCount=${metrics.accessibilityLossCount}; displayCount=${metrics.troubleshootingDisplayCount}")
            isTroubleshootingDialogDisplayed = true
            qualityMetricsMonitor.onTroubleshootingDisplayed()
            true
        }
    }

    private fun monitorQuality(
        startingQuality: Flow<Quality>,
        debugQuality: Flow<Quality?>,
        currentQuality: MutableStateFlow<Quality>,
    ) : Flow<Quality?> =
        combine(startingQuality, debugQuality) { starting, debug ->
            debug ?: starting
        }.onEach { quality ->
            currentQuality.emit(quality)
            backToHighJob?.cancel()

            quality.backToHighDelay?.let { backToHighDuration ->
                backToHighJob = coroutineScopeIo.launch {
                    delay(backToHighDuration)

                    Log.i(TAG, "Grace period expired, quality is back to High")
                    currentQuality.emit(Quality.High)
                }
            }
        }

    private fun QualityMetrics.toQuality(): Quality = when {
        // Check if that's not the first time the service is started
        lastServiceStartTimeMs == INVALID_TIME ->
            Quality.FirstTime

        // Restart is due to a crash
        lastScenarioStartTimeMs != INVALID_TIME -> {
            Log.i(TAG, "Macrion has crashed during its last session!")
            Quality.Crashed
        }

        // Restart is due to a permission removal
        else -> {
            Log.i(TAG, "Accessibility service permission was removed !")
            Quality.ExternalIssue
        }
    }

    override fun dump(writer: PrintWriter, prefix: CharSequence) {
        val contentPrefix = prefix.addDumpTabulationLvl()

        writer.apply {
            append(prefix).println("* QualityManager:")
            append(contentPrefix)
                .append("- currentQualityMetrics=${qualityMetricsMonitor.currentQualityMetrics.dumpWithTimeout()}; ")
                .append("startingQuality=${startingQuality.dumpWithTimeout()}; ")
                .append("quality=${_quality.value}; ")
                .println()
        }
    }
}
