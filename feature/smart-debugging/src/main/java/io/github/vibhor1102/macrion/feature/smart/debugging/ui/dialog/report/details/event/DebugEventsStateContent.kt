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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details.event

import android.content.Context
import android.view.ViewGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.NavBarDialogContent
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.viewModels
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOccurrenceSelection
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.feature.smart.debugging.R
import io.github.vibhor1102.macrion.feature.smart.debugging.di.DebuggingViewModelsEntryPoint
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.ReportFastScroller
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.ReportLoading
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.adapter.ReportIconTransition
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.adapter.ReportNameValueRow
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.adapter.ReportSectionHeader
import io.github.vibhor1102.macrion.core.ui.R as UiR

class DebugEventsStateContent(
    appContext: Context,
    private val selection: DebugReportOccurrenceSelection,
) : NavBarDialogContent(appContext) {
    private val viewModel: DebugEventsStateContentViewModel by viewModels(
        entryPoint = DebuggingViewModelsEntryPoint::class.java,
        creator = { debugEventStateContentViewModel() },
    )
    override fun onCreateView(container: ViewGroup): ViewGroup {
        viewModel.setOccurrence(selection)
        return ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { MacrionTheme { this@DebugEventsStateContent.Content() } }
        }
    }
    override fun onViewCreated() = Unit

    @Composable private fun Content() {
        val state = viewModel.uiState.collectAsStateWithLifecycle().value
        when (state) {
            DebugEventsStateContentUiState.Loading -> ReportLoading()
            DebugEventsStateContentUiState.Empty -> Box(Modifier.fillMaxSize())
            is DebugEventsStateContentUiState.Available -> EventStateList(state.eventsState)
        }
    }
}

@Composable
private fun EventStateList(items: List<DebugEventStateItem>) {
    val listState = rememberLazyListState()
    Box(Modifier.fillMaxSize()) {
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            items(items, key = {
                when (it) {
                    is DebugEventStateItem.Header -> "header-${it.title}"
                    is DebugEventStateItem.EventState -> "event-${it.eventId}"
                }
            }) { item ->
                when (item) {
                    is DebugEventStateItem.Header -> ReportSectionHeader(
                        title = stringResource(item.title),
                        iconRes = item.icon,
                    )
                    is DebugEventStateItem.EventState -> ReportNameValueRow(item.eventName, "") {
                        ReportIconTransition(
                            startIcon = if (item.haveChanged) (!item.isEnabled).toEventStateIcon() else null,
                            endIcon = item.isEnabled.toEventStateIcon(),
                            separator = stringResource(R.string.event_state_changed_separator),
                        )
                    }
                }
            }
        }
        ReportFastScroller(
            state = listState,
            contentDescription = stringResource(R.string.content_desc_event_occurrence_fast_scroller),
            modifier = Modifier.align(Alignment.CenterEnd),
        )
    }
}

private fun Boolean.toEventStateIcon(): Int =
    if (this) UiR.drawable.ic_confirm else UiR.drawable.ic_cancel
