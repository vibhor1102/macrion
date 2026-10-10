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
package io.github.vibhor1102.macrion.core.processing.domain

import android.content.Context
import android.content.Intent
import io.github.vibhor1102.macrion.core.base.Dumpable
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.scenario.Scenario
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionState
import io.github.vibhor1102.macrion.core.processing.domain.model.DetectionPhase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration

/** Handles the smart scenario processing. */
interface SmartProcessingRepository : Dumpable {

    /** Unique identifier of the scenario that will be/is processed. Set with [setScenarioId]. */
    val scenarioId: StateFlow<Identifier?>

    /**
     * Tells if the detection can be started or not.
     * It requires at least one event enabled on start in the current scenario to be started.
     */
    val canStartDetection: Flow<Boolean>

    /** State of the scenario processing.*/
    val detectionState: Flow<DetectionState>

    /** Includes detector startup and cleanup so UI requests can wait for a safe transition. */
    val detectionPhase: Flow<DetectionPhase>

    /** Advances whenever an active detection is told to stop, including scenario and projection stops. */
    val detectionStopSequence: StateFlow<Long>

    /** Emits the screenshot rate limit whenever execution is paused due to exceeding it. */
    val screenshotRateLimitError: Flow<Int>


    /** @return the unique identifier of the scenario that will be/is processed. */
    fun getScenarioId(): Identifier?

    /** @return true if the processing is currently running ([DetectionState.DETECTING]), false if not. */
    fun isRunning(): Boolean

    /** @return true while detection is starting or running and can be stopped. */
    fun isDetectionActive(): Boolean

    /** @return true if screen capture is currently active, whether detection is running or only loaded. */
    fun isScreenRecordActive(): Boolean
    /** True only after all detector resources have reached their initial state. */
    fun isFullyStopped(): Boolean

    /**
     * Set the scenario to be processed.
     *
     * @param identifier the unique identifier for the scenario.
     * @param markAsUsed true if the scenario should be marked as used in database. Useful to filter try scenarios and
     * other temp scenario use cases.
     */
    fun setScenarioId(identifier: Identifier, markAsUsed: Boolean = false)

    /**
     * Persist usage and set the current scenario as one operation.
     *
     * This is used for scenario changes where reporting success before the usage count has been saved would be
     * misleading to the user.
     */
    suspend fun setScenarioIdAndMarkAsUsed(identifier: Identifier)

    /**
     * Set the callback upon Android Media Projection errors.
     *
     * @param handler the callback to be called.
     */
    fun setProjectionErrorHandler(handler: () -> Unit)

    /**
     * Start the screen recording.
     * This should be called after requesting the media projection permission to the user. Ignored if the detection
     * state is different than [DetectionState.INACTIVE].
     *
     * @param resultCode the result code provided by the media projection permission request.
     * @param data the result data provided by the media projection permission request.
     */
    fun startScreenRecord(resultCode: Int, data: Intent)

    /**
     * Start the processing for the current [Scenario].
     * Ignored if the state is different from [DetectionState.RECORDING].
     *
     * @param context the Android context.
     * @param liveDebugging true if the session should generate live debugging events.
     * @param generateReport true if the session should generate a debugging report.
     * @param autoStopDuration the duration after which the detection will be stopped.
     * @return true if detector setup was accepted; detection begins asynchronously.
     */
    suspend fun startDetection(context: Context, liveDebugging: Boolean, generateReport: Boolean, autoStopDuration: Duration? = null): Boolean

    /** Begin an auto-stop countdown for the detection session that is currently running. */
    fun scheduleAutoStop(duration: Duration?)

    /**
     * Stop the processing for the current [Scenario].
     * Ignored unless detection is starting or running.
     */
    fun stopDetection()

    /**
     * Stop the processing for the current [Scenario].
     * Ignored if the state is [DetectionState.INACTIVE]. Also stops the processing if the state is
     * [DetectionState.DETECTING].
     */
    fun stopScreenRecord()
    /** Detach the stopped Smart engine while the next screen macro takes capture ownership. */
    suspend fun detachScreenRecord(): Boolean = false
    fun adoptScreenRecord() {}

    /**
     * Creates a dedicated scenario containing only the [ScreenEvent] to be tested.
     *
     * @param context the Android context.
     * @param scenario the original scenario containing the event to test
     * @param event the event to be tested.
     */
    suspend fun tryEvent(context: Context, scenario: Scenario, event: ScreenEvent)

    /**
     * Creates a dedicated scenario containing only an [ScreenEvent] with the [ScreenCondition] to be tested.
     *
     * @param context the Android context.
     * @param scenario the original scenario containing the condition to test
     * @param condition the condition to be tested.
     */
    suspend fun tryScreenCondition(context: Context, scenario: Scenario, condition: ScreenCondition)

    /**
     * Creates a dedicated scenario containing only an Event with the [Action] to be tested.
     *
     * @param context the Android context.
     * @param scenario the original scenario containing the condition to test
     * @param action the action to be tested.
     */
    suspend fun tryAction(context: Context,  scenario: Scenario, action: Action)
}
