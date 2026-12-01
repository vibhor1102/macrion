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
package io.github.vibhor1102.macrion.core.smart.debugging.domain.usecase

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
import io.github.vibhor1102.macrion.core.smart.debugging.domain.DebuggingRepository
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventOccurrence
import io.github.vibhor1102.macrion.core.domain.model.action.ExternalAction
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.transformLatest
import javax.inject.Inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Use case providing result for live image event occurrence display.
 *
 * Each [DebugLiveEventOccurrence] are provided for a maximum of displayDuration, and then reset to null. If a new
 * image event occurs during this reset timer, the new value will be immediately emitted and the reset timer restarted.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GetDebugLiveDetectionResultUseCase @Inject constructor(
    private val debuggingRepository: DebuggingRepository,
) {

    private companion object {
        private val DEFAULT_RESULT_DISPLAY_DURATION = 3.seconds
    }

    operator fun invoke(
        minDisplayDuration: Duration = DEFAULT_RESULT_DISPLAY_DURATION,
        filterNotFulfilled: Boolean = true,
    ): Flow<DebugLiveEventOccurrence?> =
        debuggingRepository.lastImageEventProcessed
            .filter { results -> results == null || !filterNotFulfilled || results.fulfilled }
            .transformLatest { results ->
                if (results == null) {
                    emit(null)
                    return@transformLatest
                }

                emit(results)
                delay(results.displayDuration(minDisplayDuration))
                emit(null)
            }

    private fun DebugLiveEventOccurrence.displayDuration(minimum: Duration): Duration =
        event.actions.fold(processingDurationMs.milliseconds) { elapsed, action ->
            elapsed + action.estimatedDuration()
        }.coerceAtLeast(minimum)

    private fun Action.estimatedDuration(): Duration = when (this) {
        is SplitAction -> subActions.maxOfOrNull { it.singleActionDuration() } ?: Duration.ZERO
        else -> singleActionDuration()
    }

    private fun Action.singleActionDuration(): Duration = when (this) {
        is Click -> waitBeforeMs.asDuration() + pressDuration.asDuration() + waitAfterMs.asDuration()
        is Swipe -> waitBeforeMs.asDuration() + swipeDuration.asDuration() + waitAfterMs.asDuration()
        is Pause -> pauseDuration.asDuration()
        is CaptureScreenshot,
        is ChangeCounter,
        is ExternalAction,
        is Intent,
        is Notification,
        is PlaySound,
        is SetText,
        is SplitAction,
        is SystemAction,
        is ToggleEvent -> Duration.ZERO
    }

    private fun Long?.asDuration(): Duration = (this ?: 0L).coerceAtLeast(0L).milliseconds
}
