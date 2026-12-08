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
package io.github.vibhor1102.macrion.scenarios.list

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioListUiState

internal enum class ScenarioHomeTab {
    SCENARIOS,
    ADVANCED,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComposeScenarioList(
    uiState: ScenarioListUiState?,
    selectedTab: ScenarioHomeTab = ScenarioHomeTab.SCENARIOS,
    onTabSelected: (ScenarioHomeTab) -> Unit = {},
    searchQuery: String,
    bitmapProvider: suspend (ScreenCondition.Image) -> Bitmap?,
    onSearchQueryChanged: (String) -> Unit,
    onSearchRequested: () -> Unit,
    onCancel: () -> Unit,
    onSelectAll: () -> Unit,
    onImportExport: () -> Unit,
    onTutorials: () -> Unit,
    onSettings: () -> Unit,
    onCreate: () -> Unit,
    onLaunch: (ScenarioListUiState.Item.ScenarioItem) -> Unit,
    onExpand: (ScenarioListUiState.Item.ScenarioItem.Valid) -> Unit,
    onExport: (ScenarioListUiState.Item.ScenarioItem.Valid) -> Unit,
    onCopy: (ScenarioListUiState.Item.ScenarioItem.Valid) -> Unit,
    onDelete: (ScenarioListUiState.Item.ScenarioItem) -> Unit,
    onSortTypeClicked: (io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortType) -> Unit,
    onSmartChipClicked: (Boolean) -> Unit,
    onDumbChipClicked: (Boolean) -> Unit,
    onSortOrderClicked: (Boolean) -> Unit,
) {
    val content = uiState?.listContent.orEmpty()
    val isSelection = uiState?.type == ScenarioListUiState.Type.SELECTION
    val isAdvancedTab = selectedTab == ScenarioHomeTab.ADVANCED && (uiState == null || isSelection)
    val configuration = LocalConfiguration.current
    val useGrid = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
        configuration.screenWidthDp / configuration.fontScale >= 600
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    when {
                        isAdvancedTab -> Text(stringResource(R.string.advanced_mode_screen_title))
                        uiState?.type == ScenarioListUiState.Type.SEARCH -> {
                            TextField(
                                value = searchQuery,
                                onValueChange = onSearchQueryChanged,
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = { Text(stringResource(R.string.menu_item_title_search)) },
                                singleLine = true,
                            )
                        }
                        else -> Text(stringResource(R.string.activity_scenario_title))
                    }
                },
                navigationIcon = {
                    if (!isAdvancedTab && uiState?.type == ScenarioListUiState.Type.SEARCH) {
                        IconButton(onClick = onCancel) {
                            Icon(
                                painterResource(R.drawable.ic_cancel),
                                contentDescription = stringResource(R.string.menu_item_title_cancel),
                            )
                        }
                    }
                },
                actions = {
                    if (isAdvancedTab) {
                        ScenarioToolbarButton(R.drawable.ic_settings, R.string.menu_item_title_settings, true, onSettings)
                        return@TopAppBar
                    }
                    val menu = uiState?.menuUiState ?: return@TopAppBar
                    if (menu.cancelItemState.visible) ScenarioToolbarButton(R.drawable.ic_cancel, R.string.menu_item_title_cancel, menu.cancelItemState.enabled, onCancel)
                    if (menu.selectAllItemState.visible) ScenarioToolbarButton(R.drawable.ic_select_all, R.string.menu_item_title_select_all, menu.selectAllItemState.enabled, onSelectAll)
                    if (menu.importExportItemState.visible) ScenarioToolbarButton(R.drawable.ic_load, R.string.menu_item_title_import, menu.importExportItemState.enabled, onImportExport)
                    if (menu.searchItemState.visible) ScenarioToolbarButton(R.drawable.ic_search, R.string.menu_item_title_search, menu.searchItemState.enabled, onSearchRequested)
                    if (menu.tutorialsItemState.visible) ScenarioToolbarButton(R.drawable.ic_tutorials, R.string.menu_item_title_export, menu.tutorialsItemState.enabled, onTutorials)
                    if (menu.settingsItemState.visible) ScenarioToolbarButton(R.drawable.ic_settings, R.string.menu_item_title_settings, menu.settingsItemState.enabled, onSettings)
                },
            )
        },
        bottomBar = {
            if (uiState == null || isSelection) {
                ScenarioHomeNavigationBar(
                    selectedTab = selectedTab,
                    onTabSelected = onTabSelected,
                )
            }
        },
        floatingActionButton = {
            if (!isAdvancedTab && isSelection && content.isNotEmpty()) {
                FloatingActionButton(
                    onClick = onCreate,
                ) { Icon(painterResource(R.drawable.ic_add), stringResource(R.string.content_desc_add_scenario)) }
            }
        },
    ) { padding ->
        when {
            isAdvancedTab -> AdvancedModePlaceholder(Modifier.fillMaxSize().padding(padding))
            uiState == null -> Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { androidx.compose.material3.CircularProgressIndicator() }
            uiState.listUnavailable -> Box(
                Modifier.fillMaxSize().padding(padding).padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(stringResource(io.github.vibhor1102.macrion.core.ui.R.string.message_scenario_list_load_retrying))
            }
            content.isEmpty() && isSelection -> EmptyScenarioList(Modifier.fillMaxSize().padding(padding), onCreate)
            useGrid -> LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier.fillMaxSize().padding(padding),
            ) {
                content.forEach { item ->
                    item(key = item.scenarioKey(), span = { GridItemSpan(if (item is ScenarioListUiState.Item.SortItem || item is ScenarioListUiState.Item.ScenarioItem.Empty) maxLineSpan else 1) }) {
                        ScenarioListContentItem(item, bitmapProvider, onLaunch, onExpand, onExport, onCopy, onDelete, onSortTypeClicked, onSmartChipClicked, onDumbChipClicked, onSortOrderClicked, Modifier)
                    }
                }
            }
            else -> LazyColumn(Modifier.fillMaxSize().padding(padding)) {
                content.forEach { item ->
                    item(key = item.scenarioKey()) {
                        ScenarioListContentItem(item, bitmapProvider, onLaunch, onExpand, onExport, onCopy, onDelete, onSortTypeClicked, onSmartChipClicked, onDumbChipClicked, onSortOrderClicked, Modifier)
                    }
                }
            }
        }
    }
}

@Composable
private fun ScenarioHomeNavigationBar(
    selectedTab: ScenarioHomeTab,
    onTabSelected: (ScenarioHomeTab) -> Unit,
) {
    NavigationBar {
        NavigationBarItem(
            selected = selectedTab == ScenarioHomeTab.SCENARIOS,
            onClick = { onTabSelected(ScenarioHomeTab.SCENARIOS) },
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_smart),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                )
            },
            label = { Text(stringResource(R.string.activity_scenario_title)) },
        )
        NavigationBarItem(
            selected = selectedTab == ScenarioHomeTab.ADVANCED,
            onClick = { onTabSelected(ScenarioHomeTab.ADVANCED) },
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_advanced_code),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                )
            },
            label = { Text(stringResource(R.string.advanced_mode_tab_title)) },
        )
    }
}

@Composable
private fun AdvancedModePlaceholder(modifier: Modifier) {
    Box(
        modifier = modifier.padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        ElevatedCard(
            modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth(),
            colors = CardDefaults.elevatedCardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            ),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_advanced_code),
                    contentDescription = null,
                    modifier = Modifier.size(40.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.height(12.dp))
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                ) {
                    Text(
                        text = stringResource(R.string.advanced_mode_wip_badge),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.advanced_mode_screen_title),
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.advanced_mode_wip_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun ScenarioToolbarButton(icon: Int, label: Int, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) {
        Icon(painterResource(icon), stringResource(label), Modifier.size(24.dp))
    }
}

@Composable
private fun ScenarioListContentItem(
    item: ScenarioListUiState.Item,
    bitmapProvider: suspend (ScreenCondition.Image) -> Bitmap?,
    onLaunch: (ScenarioListUiState.Item.ScenarioItem) -> Unit,
    onExpand: (ScenarioListUiState.Item.ScenarioItem.Valid) -> Unit,
    onExport: (ScenarioListUiState.Item.ScenarioItem.Valid) -> Unit,
    onCopy: (ScenarioListUiState.Item.ScenarioItem.Valid) -> Unit,
    onDelete: (ScenarioListUiState.Item.ScenarioItem) -> Unit,
    onSortTypeClicked: (io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortType) -> Unit,
    onSmartChipClicked: (Boolean) -> Unit,
    onDumbChipClicked: (Boolean) -> Unit,
    onSortOrderClicked: (Boolean) -> Unit,
    modifier: Modifier,
) = when (item) {
    is ScenarioListUiState.Item.SortItem -> ScenarioSortControls(item, onSortTypeClicked, onSmartChipClicked, onDumbChipClicked, onSortOrderClicked, modifier)
    is ScenarioListUiState.Item.ScenarioItem -> ScenarioListItem(item, bitmapProvider, onLaunch, onExpand, onExport, onCopy, onDelete, modifier)
}

@Composable
private fun EmptyScenarioList(modifier: Modifier, onCreate: () -> Unit) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(
            stringResource(R.string.message_empty_scenario_list),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.headlineSmall,
        )
        FloatingActionButton(
            onClick = onCreate,
            modifier = Modifier.padding(top = 24.dp),
        ) { Icon(painterResource(R.drawable.ic_add), stringResource(R.string.content_desc_add_scenario)) }
    }
}

private fun ScenarioListUiState.Item.scenarioKey(): String = when (this) {
    is ScenarioListUiState.Item.SortItem -> "sort"
    is ScenarioListUiState.Item.ScenarioItem.Valid.Dumb -> "dumb-${scenarioId}"
    is ScenarioListUiState.Item.ScenarioItem.Valid.Smart -> "smart-${scenarioId}"
    is ScenarioListUiState.Item.ScenarioItem.Empty.Dumb -> "empty-dumb-${scenarioId}"
    is ScenarioListUiState.Item.ScenarioItem.Empty.Smart -> "empty-smart-${scenarioId}"
}
