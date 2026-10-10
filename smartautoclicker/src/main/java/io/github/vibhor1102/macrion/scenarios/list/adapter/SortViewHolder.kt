/* Copyright (C) 2025 Kevin Buzeau; Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.scenarios.list.adapter

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.settings.domain.model.ScenarioSortType
import io.github.vibhor1102.macrion.scenarios.list.model.ScenarioListUiState

/** Compose-native scenario sort and filter controls. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ScenarioSortControls(
    state: ScenarioListUiState.Item.SortItem,
    onSortTypeClicked: (ScenarioSortType) -> Unit,
    onSmartChipClicked: (Boolean) -> Unit,
    onDumbChipClicked: (Boolean) -> Unit,
    onSortOrderClicked: (Boolean) -> Unit,
    onAdvancedChipClicked: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ordering: @Composable (Modifier) -> Unit = { orderingModifier ->
        // Material segmented buttons query their labels' intrinsic sizes. Keep subcomposition
        // outside the buttons; ordinary Row/Text labels support those measurements.
        BoxWithConstraints(orderingModifier) {
            val showSortIcons = maxWidth >= 380.dp
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SingleChoiceSegmentedButtonRow(Modifier.weight(1f)) {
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
                                Text(stringResource(label), Modifier.padding(start = if (showSortIcons) 8.dp else 0.dp),
                                    maxLines = 1, textAlign = TextAlign.Center,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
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
                        contentDescription = stringResource(R.string.advanced_library_sort_reverse),
                        tint = if (state.changeOrderChecked) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
    val filters: @Composable (Modifier) -> Unit = { filterModifier ->
        FlowRow(
            filterModifier,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FilterChip(
                selected = state.smartVisible,
                onClick = { onSmartChipClicked(!state.smartVisible) },
                label = { Text(stringResource(R.string.item_title_smart_scenario)) },
                leadingIcon = { Icon(painterResource(if (state.smartVisible) R.drawable.ic_confirm else R.drawable.ic_smart), null, Modifier.size(18.dp)) },
            )
            FilterChip(
                selected = state.dumbVisible,
                onClick = { onDumbChipClicked(!state.dumbVisible) },
                label = { Text(stringResource(R.string.item_title_dumb_scenario)) },
                leadingIcon = { Icon(painterResource(if (state.dumbVisible) R.drawable.ic_confirm else R.drawable.ic_dumb), null, Modifier.size(18.dp)) },
            )
            if (state.advancedAvailable) {
                FilterChip(
                    selected = state.advancedVisible,
                    onClick = { onAdvancedChipClicked(!state.advancedVisible) },
                    label = { Text(stringResource(R.string.advanced_library_filter)) },
                    leadingIcon = {
                        Icon(
                            painterResource(if (state.advancedVisible) R.drawable.ic_confirm else R.drawable.ic_advanced_code),
                            null,
                            Modifier.size(18.dp),
                        )
                    },
                )
            }

        }
    }
    Column(
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ordering(Modifier.widthIn(max = 600.dp).fillMaxWidth())
        filters(Modifier.widthIn(max = 600.dp).fillMaxWidth().padding(top = 8.dp))
    }
}
