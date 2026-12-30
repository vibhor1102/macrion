/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.smart.debugging.domain

import android.util.Log

import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugConfigurationLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.data.DebugReportLocalDataSource
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugEventOccurrenceCounterState
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugEventOccurrenceEventState
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportActivity
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportConditionTimings
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOccurrenceSelection
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOverview
import io.github.vibhor1102.macrion.core.smart.debugging.engine.DebugEngine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.shareIn
import javax.inject.Inject
import javax.inject.Singleton


@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
internal class DebuggingRepositoryImpl @Inject constructor(
    @param:Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    private val debugEngine: DebugEngine,
    private val debugConfigurationDataSource: DebugConfigurationLocalDataSource,
    private val debugReportDataSource: DebugReportLocalDataSource,
) : DebuggingRepository, IndexedDebugStateRepository {


    override val isLiveDebugging: Flow<Boolean> = debugEngine.isDebuggingSession.map { isDebuggingSession ->
        isDebuggingSession && isDebugViewEnabled()
    }

    override val lastImageEventProcessed: Flow<DebugLiveEventOccurrence?> =
        debugEngine.lastEventProcessed

    override val isDebugReportAvailable: StateFlow<Boolean> =
        debugReportDataSource.isReportAvailable


    override fun isDebugViewEnabled(): Boolean =
        debugConfigurationDataSource.isDebugViewEnabled()

    override fun isDebugReportEnabled(): Boolean =
        debugConfigurationDataSource.isDebugReportEnabled()

    @Synchronized
    override fun setDebuggingConfig(debugView: Boolean, debugReport: Boolean) {
        debugConfigurationDataSource.setDebuggingConfig(debugView, debugReport)
        if (!debugReport) debugEngine.discardReport()
    }

    override fun getLastReportOverview(): Flow<DebugReportOverview?> =
        readReportRevisions(debugReportDataSource::readOverview).currentReports()

    override fun getLastReportConditionTimings(): Flow<DebugReportConditionTimings?> =
        readReportRevisions(debugReportDataSource::readConditionTimings).currentReports()

    private val sharedReportActivity by lazy {
        readReportRevisions(debugReportDataSource::readActivity).shareIn(
            scope = CoroutineScope(ioDispatcher),
            started = SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
            replay = 1,
        )
    }

    override fun getLastReportActivity(): Flow<DebugReportActivity?> =
        sharedReportActivity.currentReports()

    override fun getOccurrenceCounterState(
        selection: DebugReportOccurrenceSelection,
    ): Flow<List<DebugEventOccurrenceCounterState>>? {
        if (!debugReportDataSource.isIndexedStorageEnabled) return null
        return readReportRevisions {
            val overview = debugReportDataSource.readOverview() ?: return@readReportRevisions emptyList()
            if (overview.scenarioId != selection.scenarioId ||
                debugReportDataSource.reportRevision.value != selection.reportRevision
            ) {
                return@readReportRevisions emptyList()
            }
            debugReportDataSource.queryCounterStateAt(selection.index).orEmpty()
        }.currentReports().map { it.orEmpty() }
    }

    override fun getOccurrenceEventState(
        selection: DebugReportOccurrenceSelection,
    ): Flow<List<DebugEventOccurrenceEventState>>? {
        if (!debugReportDataSource.isIndexedStorageEnabled) return null
        return readReportRevisions {
            val overview = debugReportDataSource.readOverview() ?: return@readReportRevisions emptyList()
            val initialEvents = overview.initialEvents ?: return@readReportRevisions emptyList()
            if (overview.scenarioId != selection.scenarioId ||
                debugReportDataSource.reportRevision.value != selection.reportRevision
            ) {
                return@readReportRevisions emptyList()
            }
            debugReportDataSource.queryEventStateAt(selection.index, initialEvents).orEmpty()
        }.currentReports().map { it.orEmpty() }
    }

    private fun <T> readReportRevisions(read: suspend () -> T?): Flow<Pair<Long, T?>> =
        debugReportDataSource.reportRevision
            .mapLatest { revision ->
                val report = try {
                    read()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w("DebugReport", "Could not read the debug report", error)
                    null
                }
                revision to report
            }
            .flowOn(ioDispatcher)

    private fun <T> Flow<Pair<Long, T?>>.currentReports(): Flow<T?> =
        filter { (revision, _) -> revision == debugReportDataSource.reportRevision.value }
            .map { (_, report) -> report }
}
