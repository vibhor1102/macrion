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
package io.github.vibhor1102.macrion.core.common.actions

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import io.github.vibhor1102.macrion.core.base.Dumpable
import io.github.vibhor1102.macrion.core.common.actions.gesture.GestureRetryPolicy
import io.github.vibhor1102.macrion.core.common.actions.model.ActionNotificationRequest
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult

interface AndroidActionExecutor: Dumpable {

    /**
     * Initialize the executor.
     *
     * No action can be executed until this method is called.
     *
     * @param service the Android AccessibilityService allowing to execute the actions. It will be kept as a weak
     * reference to avoid any potential leak, so if actions are not executed after init call, you might need to check if
     * the service is correctly started.
     */
    fun init(service: AccessibilityService, onGestureFailure: (AccessibilityService) -> Unit = {})

    /** Reset internal state. Actions currently executing will be cancelled. */
    fun resetState()

    /**
     * Release any resources held by the executor.
     * Should be called when the service is destroyed.
     */
    fun clear()

    /**
     * Dispatch a gesture to the touch screen.
     *
     * Any gestures currently in progress, whether from the user, this service, or another service, will be cancelled.
     * Waits for toolbar touches to finish and for Android to confirm completion. Explicit rejection or cancellation
     * is retried once; unresolved failure pauses execution via the initialization callback and cancels this action.
     *
     * The gesture will be dispatched as if it were performed directly on the screen by a user, so the events may be
     * affected by features such as magnification and explore by touch.
     *
     * <strong>Note:</strong> In order to dispatch gestures, your service must declare the capability by setting the
     * android.R.styleable.AccessibilityService_canPerformGestures property in its meta-data. For more information,
     * see SERVICE_META_DATA.
     *
     * @param gestureDescription The gesture to dispatch
     */
    suspend fun dispatchGesture(gestureDescription: GestureDescription)

    /** Checks readiness after waiting for idle. Returns false if the gesture was skipped. */
    suspend fun dispatchGesture(gestureDescription: GestureDescription, canDispatch: suspend () -> Boolean): Boolean

    /**
     * Dispatches a gesture with an explicit [retryPolicy].
     *
     * Multi-stroke bursts must pass [GestureRetryPolicy.NO_RETRY_AFTER_ACCEPT] so a cancelled burst
     * is never automatically re-dispatched after earlier strokes may already have landed.
     */
    suspend fun dispatchGestureWithPolicy(
        gestureDescription: GestureDescription,
        retryPolicy: GestureRetryPolicy,
        canDispatch: suspend () -> Boolean = { true },
    ): Boolean = dispatchGesture(gestureDescription, canDispatch)

    /**
     * Performs a global action.
     *
     * Such an action can be performed at any moment regardless of the current application or user location in that
     * application. For example going back, going home, opening recents, etc.
     *
     * @param globalAction Perform actions using ids like the id constants referenced below:
     * - @see AccessibilityService.GLOBAL_ACTION_BACK
     * - @see AccessibilityService.GLOBAL_ACTION_HOME
     * - @see AccessibilityService.GLOBAL_ACTION_RECENTS
     */
    fun performGlobalAction(globalAction: Int): Boolean

    /**
     * Action that sets the text of the currently focused item on the screen.
     *
     * Performing the action with an empty text will clear the text in the view. This action will also put the
     * cursor at the end of text.
     */
    fun writeTextOnFocusedItem(text: String, validate: Boolean): Boolean

    /**
     * Launch a new activity.
     *
     * As the intent is built by the user, nothing ensures it will be correctly dispatched and not cause exceptions from
     * the android framework. This method caught all those use cases and can be safely used with any intent.
     *
     * Please note that nothing ensure the intent is effectively sent if malformed.
     */
    fun startActivity(intent: Intent)

    /**
     * Send an Android broadcast
     *
     * As the intent is built by the user, nothing ensures it will be correctly dispatched and not cause exceptions from
     * the android framework. This method caught all those use cases and can be safely used with any intent.
     *
     * Please note that nothing ensure the intent is effectively sent if malformed.
     */
    fun sendBroadcast(intent: Intent)

    /**
     * Post an Android notification on the device.
     *
     * Notifications are queued and flushed periodically to avoid being flagged as spam by the system. Please note that
     * unlike all other methods from this executor, this one will return before the action is effectively executed (iow,
     * due to the queuing system).
     */
    fun postNotification(notificationRequest: ActionNotificationRequest)

    /** Fire a named external automation event. */
    fun fireExternalAction(externalActionName: String)

    /** Prepare and start a sound without blocking the UI; return before audio playback finishes. */
    suspend fun playSound(soundUri: String)

    suspend fun captureScreenshot(folderUri: String?, folderName: String?): ScreenshotCaptureResult
}
