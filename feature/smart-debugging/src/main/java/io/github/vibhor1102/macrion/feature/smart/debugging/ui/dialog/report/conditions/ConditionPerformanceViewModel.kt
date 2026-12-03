/*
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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.conditions

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.vibhor1102.macrion.core.bitmaps.BitmapRepository
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.ext.getConditionBitmap
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.recoverReportRead
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import javax.inject.Inject

@OptIn(ExperimentalCoroutinesApi::class)
class ConditionPerformanceViewModel @Inject constructor(
    debuggingRepository: DebuggingRepository,
    smartRepository: IRepository,
    private val bitmapRepository: BitmapRepository,
) : ViewModel() {

    private val sort = MutableStateFlow(ConditionPerformanceSort.TOTAL_TIME)

    val uiState: StateFlow<ConditionPerformanceUiState> = debuggingRepository.getLastReportConditionTimings()
        .flatMapLatest { recording ->
            if (recording == null) return@flatMapLatest flowOf(ConditionPerformanceUiState.NotAvailable)

            combine(
                smartRepository.observeScenarioEvents(recording.overview.scenarioId),
                sort,
            ) { (screenEvents, triggerEvents), selectedSort ->
                val screenConditions = screenEvents.toScreenConditionPerformanceSources()
                val triggerConditions = triggerEvents.toTriggerConditionPerformanceSources(screenConditions.size)
                val entries = buildConditionPerformanceReport(
                    conditions = screenConditions + triggerConditions,
                    profiles = recording.profiles,
                    sort = selectedSort,
                )
                ConditionPerformanceUiState.Available(
                    entries = entries,
                    sort = selectedSort,
                )
            }
        }
        .flowOn(Dispatchers.Default)
        .recoverReportRead(ConditionPerformanceUiState.NotAvailable)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = ConditionPerformanceUiState.Loading,
        )

    fun setSort(selectedSort: ConditionPerformanceSort) {
        sort.update { selectedSort }
    }

    fun getSort(): ConditionPerformanceSort = sort.value

    suspend fun loadConditionBitmap(condition: ScreenCondition.Image): Bitmap? =
        bitmapRepository.getConditionBitmap(condition)
}
