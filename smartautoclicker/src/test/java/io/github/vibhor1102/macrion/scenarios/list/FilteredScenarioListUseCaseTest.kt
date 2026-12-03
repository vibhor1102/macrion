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
package io.github.vibhor1102.macrion.scenarios.list

import android.content.Context
import io.github.vibhor1102.macrion.core.base.ScenarioStats
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.domain.model.scenario.ScenarioOverview
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbScenarioOverview
import io.github.vibhor1102.macrion.core.settings.domain.SettingsRepository
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortSettings
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortType
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioListUiState

import io.mockk.every
import io.mockk.mockk

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@OptIn(ExperimentalCoroutinesApi::class)
class FilteredScenarioListUseCaseTest {

    private val dumbScenariosFlow = MutableStateFlow<List<DumbScenarioOverview>>(emptyList())
    private val smartScenariosFlow = MutableStateFlow<List<ScenarioOverview>>(emptyList())
    private val sortSettingsFlow = MutableStateFlow(DEFAULT_SORT_SETTINGS)
    private val filterUiEnabledFlow = MutableStateFlow(false)
    private val searchQueryFlow = MutableStateFlow<String?>(null)

    private val mockContext: Context = mockk(relaxed = true)
    private val mockDumbRepository: IDumbRepository = mockk()
    private val mockSmartRepository: IRepository = mockk()
    private val mockSettingsRepository: SettingsRepository = mockk()

    private lateinit var useCase: FilteredScenarioListUseCase

    @Before
    fun setUp() {
        every { mockDumbRepository.scenarioOverviews } returns dumbScenariosFlow
        every { mockSmartRepository.scenarioOverviews } returns smartScenariosFlow
        every { mockSettingsRepository.scenarioSortSettings } returns sortSettingsFlow
        every { mockSettingsRepository.isFilterScenarioUiEnabledFlow } returns filterUiEnabledFlow
        useCase = createUseCase()
    }

    private fun createUseCase() = FilteredScenarioListUseCase(
        context = mockContext,
        dumbRepository = mockDumbRepository,
        settingsRepository = mockSettingsRepository,
        smartRepository = mockSmartRepository,
    )

    @Test
    fun `a failed database read withdraws the combined list and recovers with current scenarios`() = runTest {
        val old = smartScenario(id = 1, name = "Deleted while unavailable")
        val current = smartScenario(id = 2, name = "Current")
        val storedSmartScenarios = MutableStateFlow<List<ScenarioOverview>?>(listOf(old))
        every { mockSmartRepository.scenarioOverviews } returns flow {
            storedSmartScenarios.collect { emit(checkNotNull(it) { "Database unavailable" }) }
        }
        dumbScenariosFlow.value = listOf(dumbScenario(id = 1, name = "Simple"))
        val rows = mutableListOf<List<ScenarioListUiState.Item>?>()
        val retryingUseCase = createUseCase()
        backgroundScope.launch { retryingUseCase(searchQueryFlow).collect(rows::add) }
        runCurrent()
        assertEquals(listOf("Simple", old.scenario.name), scenarioItems(checkNotNull(rows.last())).map { it.displayName })

        storedSmartScenarios.value = null
        runCurrent()
        assertEquals(null, rows.last())

        storedSmartScenarios.value = listOf(current)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf("Simple", current.scenario.name), scenarioItems(checkNotNull(rows.last())).map { it.displayName })
    }

    // region filter ui disabled

    @Test
    fun `no scenarios, filter disabled, no search returns empty list`() = runTest {
        filterUiEnabledFlow.value = false
        dumbScenariosFlow.value = emptyList()
        smartScenariosFlow.value = emptyList()

        val result = useCase(searchQueryFlow).filterNotNull().first()

        assertTrue(result.isEmpty())
    }

    @Test
    fun `filter disabled, no search returns all scenarios without SortItem`() = runTest {
        filterUiEnabledFlow.value = false
        dumbScenariosFlow.value = listOf(dumbScenario(id = 1, name = "Bravo"))
        smartScenariosFlow.value = listOf(smartScenario(id = 2, name = "Alpha"))

        val result = useCase(searchQueryFlow).filterNotNull().first()

        assertEquals(2, result.size)
        assertTrue(result.none { it is ScenarioListUiState.Item.SortItem })
    }

    @Test
    fun `multi-touch only Simple scenarios remain available from the list`() = runTest {
        dumbScenariosFlow.value = listOf(dumbScenario(id = 9, name = "Multi-touch").copy(actionCount = 1))

        val item = useCase(searchQueryFlow).filterNotNull().first().single() as ScenarioListUiState.Item.ScenarioItem.Valid.Dumb

        assertEquals(9L, item.scenarioId)
        assertEquals(0, item.clickCount)
        assertEquals(0, item.swipeCount)
        assertEquals(0, item.pauseCount)
    }

    // endregion

    // region filter ui enabled – SortItem presence

    @Test
    fun `filter enabled, non-empty list has SortItem as first item`() = runTest {
        filterUiEnabledFlow.value = true
        smartScenariosFlow.value = listOf(smartScenario(id = 1, name = "Alpha"))

        val result = useCase(searchQueryFlow).filterNotNull().first()

        assertTrue(result.first() is ScenarioListUiState.Item.SortItem)
    }

    @Test
    fun `filter enabled, empty list has no SortItem`() = runTest {
        filterUiEnabledFlow.value = true
        dumbScenariosFlow.value = emptyList()
        smartScenariosFlow.value = emptyList()

        val result = useCase(searchQueryFlow).filterNotNull().first()

        assertTrue(result.none { it is ScenarioListUiState.Item.SortItem })
    }

    @Test
    fun `SortItem reflects current sort settings`() = runTest {
        filterUiEnabledFlow.value = true
        smartScenariosFlow.value = listOf(smartScenario(id = 1, name = "Alpha"))
        sortSettingsFlow.value = ScenarioSortSettings(
            type = ScenarioSortType.RECENT,
            inverted = true,
            showSmartScenario = true,
            showDumbScenario = false,
        )

        val sortItem = useCase(searchQueryFlow).filterNotNull().first()
            .filterIsInstance<ScenarioListUiState.Item.SortItem>().first()

        assertEquals(ScenarioSortType.RECENT, sortItem.sortType)
        assertEquals(true, sortItem.changeOrderChecked)
        assertEquals(true, sortItem.smartVisible)
        assertEquals(false, sortItem.dumbVisible)
    }

    // endregion

    // region visibility filter

    @Test
    fun `filter enabled, showSmart false hides smart scenarios`() = runTest {
        filterUiEnabledFlow.value = true
        sortSettingsFlow.value = DEFAULT_SORT_SETTINGS.copy(showSmartScenario = false, showDumbScenario = true)
        dumbScenariosFlow.value = listOf(dumbScenario(id = 1, name = "Dumb"))
        smartScenariosFlow.value = listOf(smartScenario(id = 2, name = "Smart"))

        val scenarios = scenarioItems(useCase(searchQueryFlow).filterNotNull().first())

        assertTrue(scenarios.all { !it.isSmart })
    }

    @Test
    fun `filter enabled, showDumb false hides dumb scenarios`() = runTest {
        filterUiEnabledFlow.value = true
        sortSettingsFlow.value = DEFAULT_SORT_SETTINGS.copy(showSmartScenario = true, showDumbScenario = false)
        dumbScenariosFlow.value = listOf(dumbScenario(id = 1, name = "Dumb"))
        smartScenariosFlow.value = listOf(smartScenario(id = 2, name = "Smart"))

        val scenarios = scenarioItems(useCase(searchQueryFlow).filterNotNull().first())

        assertTrue(scenarios.all { it.isSmart })
    }

    @Test
    fun `filter enabled, both false returns no scenario items`() = runTest {
        filterUiEnabledFlow.value = true
        sortSettingsFlow.value = DEFAULT_SORT_SETTINGS.copy(showSmartScenario = false, showDumbScenario = false)
        dumbScenariosFlow.value = listOf(dumbScenario(id = 1, name = "Dumb"))
        smartScenariosFlow.value = listOf(smartScenario(id = 2, name = "Smart"))

        val scenarios = scenarioItems(useCase(searchQueryFlow).filterNotNull().first())

        assertTrue(scenarios.isEmpty())
    }

    // endregion

    // region sort by NAME

    @Test
    fun `sort by NAME ascending orders alphabetically`() = runTest {
        filterUiEnabledFlow.value = true
        sortSettingsFlow.value = DEFAULT_SORT_SETTINGS.copy(type = ScenarioSortType.NAME, inverted = false)
        smartScenariosFlow.value = listOf(
            smartScenario(id = 1, name = "Charlie"),
            smartScenario(id = 2, name = "Alpha"),
            smartScenario(id = 3, name = "Bravo"),
        )

        val names = scenarioItems(useCase(searchQueryFlow).filterNotNull().first()).map { it.displayName }

        assertEquals(listOf("Alpha", "Bravo", "Charlie"), names)
    }

    @Test
    fun `sort by NAME descending orders reverse alphabetically`() = runTest {
        filterUiEnabledFlow.value = true
        sortSettingsFlow.value = DEFAULT_SORT_SETTINGS.copy(type = ScenarioSortType.NAME, inverted = true)
        smartScenariosFlow.value = listOf(
            smartScenario(id = 1, name = "Charlie"),
            smartScenario(id = 2, name = "Alpha"),
            smartScenario(id = 3, name = "Bravo"),
        )

        val names = scenarioItems(useCase(searchQueryFlow).filterNotNull().first()).map { it.displayName }

        assertEquals(listOf("Charlie", "Bravo", "Alpha"), names)
    }

    // endregion

    // region sort by RECENT

    @Test
    fun `sort by RECENT non-inverted orders most recent first`() = runTest {
        filterUiEnabledFlow.value = true
        sortSettingsFlow.value = DEFAULT_SORT_SETTINGS.copy(type = ScenarioSortType.RECENT, inverted = false)
        smartScenariosFlow.value = listOf(
            smartScenario(id = 1, name = "Old", lastStart = 100L),
            smartScenario(id = 2, name = "New", lastStart = 300L),
            smartScenario(id = 3, name = "Mid", lastStart = 200L),
        )

        val names = scenarioItems(useCase(searchQueryFlow).filterNotNull().first()).map { it.displayName }

        assertEquals(listOf("New", "Mid", "Old"), names)
    }

    @Test
    fun `sort by RECENT inverted orders oldest first`() = runTest {
        filterUiEnabledFlow.value = true
        sortSettingsFlow.value = DEFAULT_SORT_SETTINGS.copy(type = ScenarioSortType.RECENT, inverted = true)
        smartScenariosFlow.value = listOf(
            smartScenario(id = 1, name = "Old", lastStart = 100L),
            smartScenario(id = 2, name = "New", lastStart = 300L),
            smartScenario(id = 3, name = "Mid", lastStart = 200L),
        )

        val names = scenarioItems(useCase(searchQueryFlow).filterNotNull().first()).map { it.displayName }

        assertEquals(listOf("Old", "Mid", "New"), names)
    }

    // endregion

    // region sort by MOST_USED

    @Test
    fun `sort by MOST_USED non-inverted orders most used first`() = runTest {
        filterUiEnabledFlow.value = true
        sortSettingsFlow.value = DEFAULT_SORT_SETTINGS.copy(type = ScenarioSortType.MOST_USED, inverted = false)
        smartScenariosFlow.value = listOf(
            smartScenario(id = 1, name = "Rare", startCount = 1L),
            smartScenario(id = 2, name = "Popular", startCount = 50L),
            smartScenario(id = 3, name = "Normal", startCount = 10L),
        )

        val names = scenarioItems(useCase(searchQueryFlow).filterNotNull().first()).map { it.displayName }

        assertEquals(listOf("Popular", "Normal", "Rare"), names)
    }

    @Test
    fun `sort by MOST_USED inverted orders least used first`() = runTest {
        filterUiEnabledFlow.value = true
        sortSettingsFlow.value = DEFAULT_SORT_SETTINGS.copy(type = ScenarioSortType.MOST_USED, inverted = true)
        smartScenariosFlow.value = listOf(
            smartScenario(id = 1, name = "Rare", startCount = 1L),
            smartScenario(id = 2, name = "Popular", startCount = 50L),
            smartScenario(id = 3, name = "Normal", startCount = 10L),
        )

        val names = scenarioItems(useCase(searchQueryFlow).filterNotNull().first()).map { it.displayName }

        assertEquals(listOf("Rare", "Normal", "Popular"), names)
    }

    // endregion

    // region sort type change resets inverted

    @Test
    fun `switching sort type from inverted NAME to RECENT shows most-recent-first`() = runTest {
        filterUiEnabledFlow.value = true
        smartScenariosFlow.value = listOf(
            smartScenario(id = 1, name = "Old", lastStart = 100L),
            smartScenario(id = 2, name = "New", lastStart = 300L),
        )
        sortSettingsFlow.value = ScenarioSortSettings(
            type = ScenarioSortType.NAME,
            inverted = true,
            showSmartScenario = true,
            showDumbScenario = true,
        )

        sortSettingsFlow.value = ScenarioSortSettings(
            type = ScenarioSortType.RECENT,
            inverted = false,
            showSmartScenario = true,
            showDumbScenario = true,
        )

        val names = scenarioItems(useCase(searchQueryFlow).filterNotNull().first()).map { it.displayName }
        assertEquals(listOf("New", "Old"), names)
    }

    // endregion

    // region search query

    @Test
    fun `search query filters by name case-insensitively`() = runTest {
        filterUiEnabledFlow.value = true
        smartScenariosFlow.value = listOf(
            smartScenario(id = 1, name = "Alpha click"),
            smartScenario(id = 2, name = "Beta swipe"),
            smartScenario(id = 3, name = "ALPHA run"),
        )

        searchQueryFlow.value = "alpha"
        val result = useCase(searchQueryFlow).filterNotNull().first()

        assertTrue(result.none { it is ScenarioListUiState.Item.SortItem })
        val names = scenarioItems(result).map { it.displayName }
        assertEquals(listOf("Alpha click", "ALPHA run"), names)
    }

    @Test
    fun `search query overrides sort and filter, returns no SortItem`() = runTest {
        filterUiEnabledFlow.value = true
        sortSettingsFlow.value = DEFAULT_SORT_SETTINGS.copy(showSmartScenario = false)
        smartScenariosFlow.value = listOf(smartScenario(id = 1, name = "Alpha"))

        searchQueryFlow.value = "alpha"
        val result = useCase(searchQueryFlow).filterNotNull().first()

        assertTrue(result.none { it is ScenarioListUiState.Item.SortItem })
        assertEquals(1, scenarioItems(result).size)
    }

    @Test
    fun `clearing search query restores filter+sort mode`() = runTest {
        filterUiEnabledFlow.value = true
        smartScenariosFlow.value = listOf(smartScenario(id = 1, name = "Alpha"))

        searchQueryFlow.value = "alpha"
        searchQueryFlow.value = null
        val result = useCase(searchQueryFlow).filterNotNull().first()

        assertTrue(result.any { it is ScenarioListUiState.Item.SortItem })
    }

    // endregion

    // region helpers

    private fun scenarioItems(items: List<ScenarioListUiState.Item>): List<ScenarioListUiState.Item.ScenarioItem> =
        items.filterIsInstance<ScenarioListUiState.Item.ScenarioItem>()

    private fun smartScenario(
        id: Long,
        name: String,
        lastStart: Long = 0L,
        startCount: Long = 0L,
    ): ScenarioOverview = ScenarioOverview(
        scenario = Scenario(
            id = Identifier(databaseId = id),
            name = name,
            detectionQuality = 600,
            stats = ScenarioStats(lastStartTimestampMs = lastStart, startCount = startCount),
        ),
    )

    private fun dumbScenario(
        id: Long,
        name: String,
        lastStart: Long = 0L,
        startCount: Long = 0L,
    ) = DumbScenarioOverview(
        id = Identifier(databaseId = id), name = name, repeatCount = 1, isRepeatInfinite = false,
        maxDurationMin = 1, isDurationInfinite = true,
        stats = ScenarioStats(lastStartTimestampMs = lastStart, startCount = startCount),
        actionCount = 0, clickCount = 0, swipeCount = 0, pauseCount = 0,
    )

    // endregion

    private companion object {
        val DEFAULT_SORT_SETTINGS = ScenarioSortSettings(
            type = ScenarioSortType.NAME,
            inverted = false,
            showSmartScenario = true,
            showDumbScenario = true,
        )
    }
}
