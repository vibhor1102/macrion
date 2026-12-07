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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details.condition

import android.content.Context
import android.graphics.Bitmap
import android.view.ViewGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.NavBarDialogContent
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.viewModels
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.feature.smart.debugging.R
import io.github.vibhor1102.macrion.feature.smart.debugging.di.DebuggingViewModelsEntryPoint
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.ReportFastScroller
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.ReportLoading
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.ReportEmptyMessage
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details.DebugReportEventOccurrenceUiState
import kotlinx.coroutines.flow.StateFlow
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.adapter.ReportKeyValueCard
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.adapter.ReportTriggerConditionCard
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details.condition.adapter.ScreenConditionResultRow
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details.condition.adapter.ScreenConditionResultState
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.preview.ConditionPreviewData
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.preview.ConditionPreviewDialog

class DebugConditionContent(
    appContext: Context,
    private val eventState: StateFlow<DebugReportEventOccurrenceUiState>,
    private val eventOccurrence: DebugReportEventOccurrence,
) : NavBarDialogContent(appContext) {
    private val viewModel: DebugConditionContentViewModel by viewModels(
        entryPoint = DebuggingViewModelsEntryPoint::class.java,
        creator = { debugConditionContentViewModel() },
    )
    override fun onCreateView(container: ViewGroup): ViewGroup {
        return ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent { MacrionTheme { this@DebugConditionContent.Content() } }
        }
    }
    override fun onViewCreated() = Unit

    @Composable private fun Content() {
        val state = eventState.collectAsStateWithLifecycle().value
        var previewData by remember { mutableStateOf<ConditionPreviewData?>(null) }
        Box(Modifier.fillMaxSize()) {
            when (state) {
                DebugReportEventOccurrenceUiState.Loading -> ReportLoading()
                DebugReportEventOccurrenceUiState.Unavailable -> ReportEmptyMessage(
                    stringResource(R.string.title_condition_performance_unavailable),
                )
                is DebugReportEventOccurrenceUiState.Available -> ConditionOccurrenceList(
                    items = remember(state.event, eventOccurrence) { viewModel.getItems(state.event, eventOccurrence) },
                    bitmapProvider = viewModel::loadConditionBitmap,
                    onThumbnailClick = { screenItem, bitmap, bitmapFailed ->
                        previewData = ConditionPreviewData(screenItem.condition, bitmap, bitmapFailed)
                    },
                    onTriggerThumbnailClick = { triggerCondition ->
                        previewData = ConditionPreviewData(triggerCondition)
                    },
                )
            }
            previewData?.let { data ->
                ConditionPreviewDialog(
                    data = data,
                    onDismiss = { previewData = null },
                    bitmapProvider = viewModel::loadConditionBitmap,
                )
            }
        }
    }
}

@Composable
private fun ConditionOccurrenceList(
    items: List<EventOccurrenceItem>,
    bitmapProvider: suspend (ScreenCondition.Image) -> Bitmap?,
    onThumbnailClick: (EventOccurrenceItem.Screen, Bitmap?, Boolean) -> Unit,
    onTriggerThumbnailClick: (TriggerCondition) -> Unit,
) {
    val listState = rememberLazyListState()
    Box(Modifier.fillMaxSize()) {
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            items(items, key = {
                when (it) {
                    is EventOccurrenceItem.Header -> "header"
                    is EventOccurrenceItem.Screen -> "screen-${it.id}"
                    is EventOccurrenceItem.Trigger -> "trigger-${it.id}"
                }
            }) { item ->
                when (item) {
                    is EventOccurrenceItem.Header -> ReportKeyValueCard(
                        title = stringResource(R.string.item_event_occurrence_details_header_title),
                        value = item.conditionOperatorValueText,
                    )
                    is EventOccurrenceItem.Screen -> ScreenConditionOccurrenceItem(
                        item = item,
                        bitmapProvider = bitmapProvider,
                        onThumbnailClick = onThumbnailClick,
                    )
                    is EventOccurrenceItem.Trigger -> ReportTriggerConditionCard(
                        name = item.conditionName,
                        description = item.description,
                        iconRes = item.iconRes,
                        onThumbnailClick = { onTriggerThumbnailClick(item.condition) },
                    )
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

@Composable
private fun ScreenConditionOccurrenceItem(
    item: EventOccurrenceItem.Screen,
    bitmapProvider: suspend (ScreenCondition.Image) -> Bitmap?,
    onThumbnailClick: (EventOccurrenceItem.Screen, Bitmap?, Boolean) -> Unit,
) {
    val imageCondition = item.condition as? ScreenCondition.Image
    var bitmap by remember(imageCondition) { mutableStateOf<Bitmap?>(null) }
    var bitmapFailed by remember(imageCondition) { mutableStateOf(false) }
    LaunchedEffect(imageCondition) {
        if (imageCondition != null) {
            val loaded = bitmapProvider(imageCondition)
            bitmap = loaded
            bitmapFailed = loaded == null
        }
    }
    ScreenConditionResultRow(
        state = ScreenConditionResultState(item, bitmap, bitmapFailed),
        onThumbnailClick = { onThumbnailClick(item, bitmap, bitmapFailed) },
    )
}
