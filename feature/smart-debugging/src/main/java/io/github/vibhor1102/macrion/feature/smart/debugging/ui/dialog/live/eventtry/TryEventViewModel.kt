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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.eventtry

import android.content.Context
import androidx.annotation.DrawableRes

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import io.github.vibhor1102.macrion.core.base.PlaybackPreview
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.OR
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Intent
import io.github.vibhor1102.macrion.core.domain.model.action.Notification
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.PlaySound
import io.github.vibhor1102.macrion.core.domain.model.action.CaptureScreenshot
import io.github.vibhor1102.macrion.core.domain.model.action.SetText
import io.github.vibhor1102.macrion.core.domain.model.action.Swipe
import io.github.vibhor1102.macrion.core.domain.model.action.SystemAction
import io.github.vibhor1102.macrion.core.domain.model.action.ToggleEvent
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.event.Event
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.domain.SmartProcessingRepository
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.domain.usecase.GetDebugLiveDetectionResultUseCase
import io.github.vibhor1102.macrion.feature.smart.debugging.R
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.TryEventActionsItem
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.EventResultUiState
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.ScreenConditionResultUiState
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.mapping.toConditionUiState
import io.github.vibhor1102.macrion.core.domain.model.action.ExternalAction

import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.collections.map
import kotlin.collections.toMutableList
import kotlin.time.Duration.Companion.milliseconds
import io.github.vibhor1102.macrion.core.ui.R as UiR


@OptIn(ExperimentalCoroutinesApi::class)
class TryElementViewModel @Inject constructor(
    @ApplicationContext context: Context,
    detectionResultUseCase: GetDebugLiveDetectionResultUseCase,
    private val smartProcessingRepository: SmartProcessingRepository,
) : ViewModel() {

    private var tryStartJob: Job? = null
    private var activePreview: PlaybackPreview? = null

    private val isPlaying: Flow<Boolean> = smartProcessingRepository.detectionState
        .map { state -> state == DetectionState.DETECTING }
        .distinctUntilChanged()

    /** The info on the last positive detection. */
    val displayResults: Flow<EventResultUiState?> = detectionResultUseCase
        .invoke(minDisplayDuration = POSITIVE_VALUE_DISPLAY_TIMEOUT_MS, filterNotFulfilled = false)
        .combine(isPlaying) { result, isPlaying ->
            if (isPlaying) result?.toUiState(context) else null
        }

    fun startTry(context: Context, scenario: Scenario, screenEvent: ScreenEvent) {
        tryStartJob?.cancel()
        tryStartJob = viewModelScope.launch {
            delay(500)
            val preview = smartProcessingRepository.tryEvent(context, scenario, screenEvent) ?: return@launch
            if (isActive) activePreview = preview else preview.stop()
        }
    }

    fun stopTry() {
        tryStartJob?.cancel()
        tryStartJob = null
        val preview = activePreview
        activePreview = null
        preview?.stop()
    }

    override fun onCleared() {
        stopTry()
        super.onCleared()
    }
}

private fun DebugLiveEventOccurrence.toUiState(context: Context): EventResultUiState =
    EventResultUiState(
        eventIcon = event.getDebugIcon(),
        eventFulfilled = fulfilled,
        eventName = event.name,
        eventConditionOperator = event.getConditionOperatorText(context),
        eventDuration = context.getDurationText(processingDurationMs),
        actions = event.actions.toActionItems(),
        detectionResults = conditionsResults.toUiState(),
    )

private fun List<DebugLiveEventConditionResult>.toUiState(): List<ScreenConditionResultUiState> =
    mapNotNull { result ->
        if (result !is DebugLiveEventConditionResult.Screen) return@mapNotNull null
        else result.toConditionUiState()
    }

private fun List<Action>.toActionItems(): List<TryEventActionsItem> =
    if (size <= 5) map { action -> TryEventActionsItem(action.getDebugIcon()) }
    else subList(0, 4)
        .map { action -> TryEventActionsItem(action.getDebugIcon()) }
        .toMutableList()
        .apply { add(TryEventActionsItem(UiR.drawable.ic_more)) }

@DrawableRes
private fun Event.getDebugIcon(): Int =
    when (this) {
        is ScreenEvent -> UiR.drawable.ic_condition
        is TriggerEvent -> UiR.drawable.ic_trigger_event
    }

@DrawableRes
private fun Action.getDebugIcon(): Int =
    when (this) {
        is ChangeCounter -> UiR.drawable.ic_change_counter
        is ExternalAction -> UiR.drawable.ic_external_action
        is Click -> UiR.drawable.ic_click
        is Intent -> UiR.drawable.ic_intent
        is Notification -> UiR.drawable.ic_action_notification
        is Pause -> UiR.drawable.ic_wait
        is PlaySound -> UiR.drawable.ic_action_play_sound
        is CaptureScreenshot -> UiR.drawable.ic_action_screenshot
        is SetText -> UiR.drawable.ic_action_set_text
        is Swipe -> UiR.drawable.ic_swipe
        is SystemAction -> UiR.drawable.ic_action_system
        is ToggleEvent -> UiR.drawable.ic_toggle_event
        is SplitAction -> io.github.vibhor1102.macrion.core.ui.R.drawable.ic_simultaneous_touch
    }

private fun Event.getConditionOperatorText(context: Context): String =
    when (conditionOperator) {
        AND -> context.getString(UiR.string.condition_operator_and)
        OR -> context.getString(UiR.string.condition_operator_or)
        else -> ""
    }

private fun Context.getDurationText(durationMs: Long): String =
    "$durationMs${getString(UiR.string.dropdown_label_time_unit_ms)}"

/** Delay before removing the last positive result display in debug. */
private val POSITIVE_VALUE_DISPLAY_TIMEOUT_MS = 1500.milliseconds
