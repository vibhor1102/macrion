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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details

import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle

import io.github.vibhor1102.macrion.core.common.overlays.base.viewModels
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.NavBarDialog
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.NavBarDialogContent
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.navbar.DialogNavigationItem
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.report.DebugReportOccurrenceSelection
import io.github.vibhor1102.macrion.core.ui.bindings.dialogs.DialogNavigationButton
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.feature.smart.debugging.R
import io.github.vibhor1102.macrion.feature.smart.debugging.di.DebuggingViewModelsEntryPoint
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details.condition.DebugConditionContent
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details.counter.DebugCounterStateContent
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.details.event.DebugEventsStateContent
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.report.timeline.adapter.ReportOccurrenceMetadata
import io.github.vibhor1102.macrion.feature.smart.debugging.utils.formatDebugTimelineTimestamp

import android.app.Dialog
import kotlinx.coroutines.launch
import kotlin.getValue
import io.github.vibhor1102.macrion.core.ui.R as UiR


/** Displays the content of the current debug report. */
class DebugReportEventOccurrenceDetailsDialog(
    private val selection: DebugReportOccurrenceSelection,
): NavBarDialog(UiR.style.AppTheme) {

    private val eventOccurrence = selection.occurrence

    /** View model for this dialog. */
    private val viewModel: DebugReportEventOccurrenceDetailsViewModel by viewModels(
        entryPoint = DebuggingViewModelsEntryPoint::class.java,
        creator = { debugReportEventOccurrenceViewModel() },
    )

    override fun onCreateView(): ViewGroup {
        return super.onCreateView().also {
            topBarBinding.apply {
                setButtonVisibility(DialogNavigationButton.DELETE, View.GONE)
                setButtonVisibility(DialogNavigationButton.SAVE, View.GONE)
            }

            val timestampText = context.getString(
                if (eventOccurrence.detectedAtNs != null) R.string.item_event_occurrence_detected_at
                else R.string.item_event_occurrence_recorded_at,
                (eventOccurrence.detectedAtNs?.div(NANOSECONDS_PER_MILLISECOND)
                    ?: eventOccurrence.relativeTimestampMs).formatDebugTimelineTimestamp(),
            )
            val occurrenceText = when (eventOccurrence) {
                is DebugReportEventOccurrence.ScreenEvent -> context.getString(
                    R.string.item_event_occurrence_frame_number,
                    eventOccurrence.frameNumber,
                )
                is DebugReportEventOccurrence.TriggerEvent ->
                    context.getString(R.string.item_event_occurrence_trigger)
            }
            setPersistentHeader(ComposeView(context).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
                setContent {
                    MacrionTheme {
                        ReportOccurrenceMetadata(timestampText, occurrenceText)
                    }
                }
            })

            viewModel.setOccurrence(selection.scenarioId, eventOccurrence)
        }
    }

    override fun navigationItems(): List<DialogNavigationItem> = listOf(
        DialogNavigationItem(R.id.page_conditions, UiR.drawable.ic_condition, R.string.menu_item_debug_event_occurrence_conditions),
        DialogNavigationItem(R.id.page_events_state, UiR.drawable.ic_toggle_event, R.string.menu_item_debug_event_occurrence_events_state),
        DialogNavigationItem(R.id.page_counters, UiR.drawable.ic_change_counter, R.string.menu_item_debug_event_occurrence_counters),
    )

    override fun onCreateContent(navItemId: Int): NavBarDialogContent =
        when (navItemId) {
            R.id.page_conditions -> DebugConditionContent(
                appContext = context.applicationContext,
                eventState = viewModel.uiState,
                eventOccurrence = eventOccurrence,
            )

            R.id.page_events_state -> DebugEventsStateContent(
                appContext = context.applicationContext,
                selection = selection,
            )

            R.id.page_counters -> DebugCounterStateContent(
                appContext = context.applicationContext,
                selection = selection,
            )

            else -> throw IllegalArgumentException("Unknown menu id $navItemId")
    }

    override fun onDialogCreated(dialog: Dialog) {
        super.onDialogCreated(dialog)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.uiState.collect(::updateUiState) }
            }
        }
    }

    override fun onDialogButtonPressed(buttonType: DialogNavigationButton) {
        when (buttonType) {
            DialogNavigationButton.DISMISS -> {
                back()
                return
            }

            DialogNavigationButton.SAVE -> Unit
            DialogNavigationButton.DELETE -> Unit
        }
    }

    private fun updateUiState(uiState: DebugReportEventOccurrenceUiState) {
        val eventName = (uiState as? DebugReportEventOccurrenceUiState.Available)?.event?.name
        topBarBinding.setTitle(eventName.orEmpty())
    }
}

private const val NANOSECONDS_PER_MILLISECOND = 1_000_000L
