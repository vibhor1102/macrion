/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.scenarios.list

import android.content.Context
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.library.AdvancedMacroCatalogRepository
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenario
import io.github.vibhor1102.macrion.core.dumb.domain.model.Repeatable
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortSettings
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortType
import io.github.vibhor1102.macrion.core.ui.utils.formatDuration
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioListUiState
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortItem
import io.github.vibhor1102.macrion.core.settings.domain.model.sortedByScenarioSortSettings

import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import javax.inject.Inject
import kotlin.time.Duration.Companion.minutes

class FilteredScenarioListUseCase @Inject constructor(
    @ApplicationContext context: Context,
    dumbRepository: IDumbRepository,
    private val settingsRepository: SettingsRepository,
    private val smartRepository: IRepository,
    private val advancedCatalog: AdvancedMacroCatalogRepository,
) {

    /** The three execution models share their library presentation, not their saved identities. */
    private val allScenarios: Flow<List<ScenarioListUiState.Item>> =
        combine(dumbRepository.dumbScenarios, smartRepository.scenarios, advancedCatalog.catalog) {
                dumbList, smartList, advancedList ->
            mutableListOf<ScenarioListUiState.Item>().apply {
                addAll(dumbList.map { it.toItem(context) })
                addAll(smartList.map { it.toItem() })
                addAll(advancedList.map { ScenarioListUiState.Item.Advanced(it) })
            }
        }

    /** Shared search and sort preserve each mode's own catalog identity and usage statistics. */
    operator fun invoke(searchQuery: Flow<String?>): Flow<List<ScenarioListUiState.Item>> =
        combine(
            allScenarios,
            searchQuery,
            settingsRepository.scenarioSortSettings,
            settingsRepository.isFilterScenarioUiEnabledFlow,
        ) { scenarios, searchQuery, sortConfig, filtersEnabled ->
            if (searchQuery == null) {
                if (filtersEnabled) {
                    val filteredAndSortedItems = scenarios.sortAndFilter(sortConfig)
                    val sortItem = ScenarioListUiState.Item.SortItem(
                        sortType = sortConfig.type,
                        smartVisible = sortConfig.showSmartScenario,
                        dumbVisible = sortConfig.showDumbScenario,
                        changeOrderChecked = sortConfig.inverted,
                        advancedVisible = sortConfig.showAdvancedScenario,
                        advancedAvailable = advancedCatalog.enabled,
                    )

                    buildList {
                        if (scenarios.isNotEmpty()) add(sortItem)
                        addAll(filteredAndSortedItems)
                    }
                } else {
                    scenarios
                }
            } else {
                scenarios.filterByName(searchQuery)
            }
        }


    private suspend fun Scenario.toItem(): ScenarioListUiState.Item.ScenarioItem =
        if (eventCount == 0) ScenarioListUiState.Item.ScenarioItem.Empty.Smart(
            scenario = this,
            lastStartTimestamp = stats?.lastStartTimestampMs ?: 0,
            startCount = stats?.startCount ?: 0
        )
        else ScenarioListUiState.Item.ScenarioItem.Valid.Smart(
            scenario = this,
            eventsItems = smartRepository.getScreenEvents(id.databaseId).map { event ->
                ScenarioListUiState.Item.ScenarioItem.Valid.Smart.EventItem(
                    id = event.id.databaseId,
                    eventName = event.name,
                    actionsCount = event.actions.size,
                    conditionsCount = event.conditions.size,
                    firstCondition = if (event.conditions.isNotEmpty()) event.conditions.first() else null,
                )
            },
            triggerEventCount = smartRepository.getTriggerEvents(id.databaseId).size,
            detectionQuality = detectionQuality,
            lastStartTimestamp = stats?.lastStartTimestampMs ?: 0,
            startCount = stats?.startCount ?: 0
        )

    private fun DumbScenario.toItem(context: Context): ScenarioListUiState.Item.ScenarioItem =
        if (dumbActions.isEmpty()) ScenarioListUiState.Item.ScenarioItem.Empty.Dumb(
            scenario = this,
            lastStartTimestamp = stats?.lastStartTimestampMs ?: 0,
            startCount = stats?.startCount ?: 0
        )
        else ScenarioListUiState.Item.ScenarioItem.Valid.Dumb(
            scenario = this,
            clickCount = dumbActions.count { it is DumbAction.DumbClick },
            swipeCount = dumbActions.count { it is DumbAction.DumbSwipe },
            pauseCount = dumbActions.count { it is DumbAction.DumbPause },
            repeatText = getRepeatDisplayText(context),
            maxDurationText = getMaxDurationDisplayText(context),
            lastStartTimestamp = stats?.lastStartTimestampMs ?: 0,
            startCount = stats?.startCount ?: 0
        )
}

private fun List<ScenarioListUiState.Item>.filterByName(
    filter: String
): List<ScenarioListUiState.Item> =
    mapNotNull { scenario ->
        if (scenario.libraryName().contains(filter, true)) scenario else null
    }

private fun ScenarioListUiState.Item.libraryName(): String = when (this) {
    is ScenarioListUiState.Item.Advanced -> macro.name
    is ScenarioListUiState.Item.ScenarioItem -> displayName
    is ScenarioListUiState.Item.SortItem -> error("Sort controls have no macro name")
}

private fun Repeatable.getRepeatDisplayText(context: Context): String =
    if (isRepeatInfinite) context.getString(R.string.item_desc_dumb_scenario_repeat_infinite)
    else context.resources.getQuantityString(
        R.plurals.item_desc_dumb_scenario_repeat_count,
        repeatCount,
        repeatCount,
    )

private fun DumbScenario.getMaxDurationDisplayText(context: Context): String =
    if (isDurationInfinite) context.getString(R.string.item_desc_dumb_scenario_max_duration_infinite)
    else context.getString(
        R.string.item_desc_dumb_scenario_max_duration,
        formatDuration(maxDurationMin.minutes.inWholeMilliseconds),
    )

private fun Collection<ScenarioListUiState.Item>.sortAndFilter(
    sortConfig: ScenarioSortSettings,
): Collection<ScenarioListUiState.Item> {

    val filteredList = filter { item ->
        when (item) {
            is ScenarioListUiState.Item.Advanced -> sortConfig.showAdvancedScenario
            is ScenarioListUiState.Item.ScenarioItem ->
                (sortConfig.showSmartScenario && item.scenario is Scenario) ||
                    (sortConfig.showDumbScenario && item.scenario is DumbScenario)
            is ScenarioListUiState.Item.SortItem -> false
        }
    }

    return filteredList.sortedByScenarioSortSettings(sortConfig) { scenario ->
        when (scenario) {
            is ScenarioListUiState.Item.Advanced -> ScenarioSortItem(
                uuid = scenario.macro.id,
                name = scenario.macro.name,
                lastStartTimestamp = scenario.macro.lastStartTimestamp,
                startCount = scenario.macro.startCount,
            )
            is ScenarioListUiState.Item.ScenarioItem -> ScenarioSortItem(
                id = when (val sourceScenario = scenario.scenario) {
                    is Scenario -> sourceScenario.id.databaseId
                    is DumbScenario -> sourceScenario.id.databaseId
                    else -> error("Unsupported scenario type: ${sourceScenario::class}")
                },
                name = scenario.displayName,
                lastStartTimestamp = scenario.lastStartTimestamp,
                startCount = scenario.startCount,
            )
            is ScenarioListUiState.Item.SortItem -> error("Sort controls cannot be sorted as macros")
        }
    }
}
