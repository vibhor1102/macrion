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
package io.github.vibhor1102.macrion.scenarios.list

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedIconToggleButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortType
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioListUiState
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** Compose-native scenario sort and filter controls. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScenarioSortControls(
    state: ScenarioListUiState.Item.SortItem,
    onSortTypeClicked: (ScenarioSortType) -> Unit,
    onSmartChipClicked: (Boolean) -> Unit,
    onDumbChipClicked: (Boolean) -> Unit,
    onSortOrderClicked: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val configuration = LocalConfiguration.current
    val textWidthDp = configuration.screenWidthDp / configuration.fontScale
    val wideLayout = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE && textWidthDp >= 640
    val showSortIcons = textWidthDp >= 400
    val ordering: @Composable (Modifier) -> Unit = { orderingModifier ->
        Box(orderingModifier, contentAlignment = Alignment.Center) {
            SingleChoiceSegmentedButtonRow {
                listOf(
                    Triple(R.drawable.ic_sort_name, R.string.item_scenario_filter_by_name, ScenarioSortType.NAME),
                    Triple(R.drawable.ic_sort_recent, R.string.item_scenario_filter_by_recent, ScenarioSortType.RECENT),
                    Triple(R.drawable.ic_most_used, R.string.item_scenario_filter_by_most_used, ScenarioSortType.MOST_USED),
                ).forEachIndexed { index, (icon, label, type) ->
                    SegmentedButton(
                        selected = state.sortType == type,
                        onClick = { onSortTypeClicked(type) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = 3),
                        icon = {},
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (showSortIcons) Icon(painterResource(icon), null, Modifier.size(18.dp))
                            Text(
                                stringResource(label),
                                Modifier.padding(start = if (showSortIcons) 8.dp else 0.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
    val filters: @Composable (Modifier) -> Unit = { filterModifier ->
        Row(filterModifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = state.smartVisible,
                onClick = { onSmartChipClicked(!state.smartVisible) },
                label = { Text(stringResource(R.string.item_title_smart_scenario)) },
                leadingIcon = { Icon(painterResource(if (state.smartVisible) UiR.drawable.ic_confirm else R.drawable.ic_smart), null, Modifier.size(18.dp)) },
            )
            FilterChip(
                selected = state.dumbVisible,
                onClick = { onDumbChipClicked(!state.dumbVisible) },
                label = { Text(stringResource(R.string.item_title_dumb_scenario)) },
                leadingIcon = { Icon(painterResource(if (state.dumbVisible) UiR.drawable.ic_confirm else R.drawable.ic_dumb), null, Modifier.size(18.dp)) },
            )
            OutlinedIconToggleButton(
                checked = state.changeOrderChecked,
                onCheckedChange = onSortOrderClicked,
                colors = IconButtonDefaults.outlinedIconToggleButtonColors(
                    containerColor = androidx.compose.ui.graphics.Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    checkedContentColor = MaterialTheme.colorScheme.onPrimary,
                    checkedContainerColor = MaterialTheme.colorScheme.primary,
                ),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Icon(
                    painterResource(R.drawable.ic_sort_order),
                    contentDescription = stringResource(R.string.content_desc_reverse_scenario_sort),
                    tint = if (state.changeOrderChecked) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
    if (wideLayout) {
        Row(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            ordering(Modifier.weight(1f).padding(end = 8.dp))
            filters(Modifier)
        }
    } else {
        Column(modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            ordering(Modifier.fillMaxWidth().padding(horizontal = 32.dp))
            filters(Modifier.padding(top = 8.dp))
        }
    }
}
