/*
 * Copyright (C) 2024 Kevin Buzeau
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

import android.util.Log

import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers
import io.github.vibhor1102.macrion.core.common.quality.data.INVALID_TIME
import io.github.vibhor1102.macrion.core.common.quality.data.QualityDataSource
import io.github.vibhor1102.macrion.core.common.quality.data.QualityMetrics

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class QualityMetricsMonitor @Inject constructor(
    private val qualityDataSource: QualityDataSource,
    @Dispatcher(HiltCoroutineDispatchers.IO) ioDispatcher: CoroutineDispatcher,
) {

    private val coroutineScopeIo: CoroutineScope =
        CoroutineScope(SupervisorJob() + ioDispatcher)

    private val updates = Channel<(QualityMetrics) -> QualityMetrics>(Channel.UNLIMITED)
    private val startingMetrics = MutableStateFlow<QualityMetrics?>(null)

    internal val currentQualityMetrics: Flow<QualityMetrics> = qualityDataSource.qualityMetrics()
    internal val startingQualityMetrics: Flow<QualityMetrics> = startingMetrics.filterNotNull()

    init {
        coroutineScopeIo.launch {
            try {
                // The diagnostic baseline must describe the previous session, before this process writes.
                startingMetrics.value = try {
                    currentQualityMetrics.first()
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "Failed to read initial quality metrics", error)
                    QualityMetrics.EMPTY
                }
                for (update in updates) {
                    try {
                        qualityDataSource.edit { update(it) }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w(TAG, "Failed to persist quality metrics update", error)
                    }
                }
            } finally {
                updates.cancel()
            }
        }
    }

    fun onServiceConnected() {
        val startedAt = System.currentTimeMillis()
        updates.trySend { currentMetrics ->
            val lostAccessibility = currentMetrics.lastServiceStartTimeMs != INVALID_TIME &&
                currentMetrics.lastScenarioStartTimeMs == INVALID_TIME
            currentMetrics.copy(
                lastServiceStartTimeMs = startedAt,
                accessibilityLossCount = currentMetrics.accessibilityLossCount + if (lostAccessibility) 1 else 0,
            )
        }
    }

    fun onServiceForegroundStart() {
        val startedAt = System.currentTimeMillis()
        updates.trySend { it.copy(lastScenarioStartTimeMs = startedAt) }
    }

    fun onServiceForegroundEnd() {
        updates.trySend { it.copy(lastScenarioStartTimeMs = INVALID_TIME) }
    }

    fun onServiceUnbind() {
        Log.w(TAG, "Accessibility service is unbound. If you haven't touched the accessibility permission, this " +
                " means your Android device manufacturer does not comply with Android standards and have decided to kill" +
                " Macrion."
        )
    }

    internal fun onTroubleshootingDisplayed() {
        updates.trySend { it.copy(troubleshootingDisplayCount = it.troubleshootingDisplayCount + 1) }
    }
}

private const val TAG = "QualityMonitor"
