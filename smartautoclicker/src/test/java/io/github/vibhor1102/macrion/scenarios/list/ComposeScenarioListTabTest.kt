/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.scenarios.list

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioListUiState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ComposeScenarioListTabTest {

    @get:Rule
    val composeRule = createEmptyComposeRule()

    @Test
    fun switchingBetweenScenariosAndAdvancedTabPreservesExistingUiAndShowsWipMessage() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        val selectedTab = mutableStateOf(ScenarioHomeTab.SCENARIOS)
        val uiState = ScenarioListUiState(
            type = ScenarioListUiState.Type.SELECTION,
            listUnavailable = false,
            menuUiState = ScenarioListUiState.Menu.Selection(
                searchEnabled = false,
            ),
            listContent = emptyList(),
        )

        activity.setContent {
            MacrionTheme {
                ComposeScenarioList(
                    uiState = uiState,
                    selectedTab = selectedTab.value,
                    onTabSelected = { selectedTab.value = it },
                    searchQuery = "",
                    bitmapProvider = { null },
                    onSearchQueryChanged = {},
                    onSearchRequested = {},
                    onCancel = {},
                    onSelectAll = {},
                    onImportExport = {},
                    onTutorials = {},
                    onSettings = {},
                    onCreate = {},
                    onLaunch = {},
                    onExpand = {},
                    onExport = {},
                    onCopy = {},
                    onDelete = {},
                    onSortTypeClicked = {},
                    onSmartChipClicked = {},
                    onDumbChipClicked = {},
                    onSortOrderClicked = {},
                )
            }
        }

        val scenariosLabel = activity.getString(R.string.activity_scenario_title)
        val advancedTabLabel = activity.getString(R.string.advanced_mode_tab_title)
        val emptyTitle = activity.getString(R.string.advanced_mode_empty_title)
        val trustBadge = activity.getString(R.string.advanced_mode_trust_badge)
        val createDesc = activity.getString(R.string.content_desc_add_scenario)

        composeRule.onNodeWithContentDescription(createDesc).assertIsDisplayed()

        composeRule.onNodeWithText(advancedTabLabel).performClick()
        composeRule.onNodeWithText(trustBadge).assertIsDisplayed()
        composeRule.onNodeWithText(emptyTitle).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(createDesc).assertDoesNotExist()

        composeRule.onNodeWithText(scenariosLabel).performClick()
        composeRule.onNodeWithContentDescription(createDesc).assertIsDisplayed()
    }
}
