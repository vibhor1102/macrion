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
package io.github.vibhor1102.macrion.core.common.actions

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import io.github.vibhor1102.macrion.core.base.Dumpable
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
    fun init(service: AccessibilityService)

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
     * Method will return only once the gesture is dispatched.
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

    /** Await the Android callback and report whether the gesture completed successfully. */
    suspend fun dispatchGestureResult(gestureDescription: GestureDescription): Boolean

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
     * @return whether Android accepted the request. This does not verify the resulting screen or a saved screenshot.
     */
    fun performGlobalAction(globalAction: Int): Boolean

    /**
     * Action that sets the text of the currently focused item on the screen.
     *
     * Performing the action with an empty text will clear the text in the view. This action will also put the
     * cursor at the end of text.
     * @param validate also submit with the focused field's IME Enter action when supported.
     * @return whether writing (and requested submission) was accepted. This does not verify the text in the app.
     */
    fun writeTextOnFocusedItem(text: String, validate: Boolean): Boolean

    /** Replace the device clipboard with plain text; true means the request returned without rejection. */
    fun copyToClipboard(text: String): Boolean

    /** Clear the device clipboard. Older Android versions replace it with empty plain text. */
    fun clearClipboard(): Boolean

    /** Optionally copy [text] first, then ask the focused accessibility field to paste. Never reads clipboard text. */
    fun pasteClipboard(text: String? = null): Boolean

    /** Request a short system text toast. True confirms submission, not visible delivery. */
    fun showToast(message: String): Boolean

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

    /** Play an audio notification sound from the given URI. */
    fun playSound(soundUri: String)

    /**
     * Capture and finish saving a screenshot before returning. Distinguish a
     * rate-limit rejection from unavailable pixels or a failed file write.
     * folderName is a cached display label; folderUri selects a custom folder.
     */
    suspend fun captureScreenshot(folderUri: String?, folderName: String?): ScreenshotCaptureResult
}

/** The maximum supported duration for a gesture. This limitation comes from Android GestureStroke API.  */
const val GESTURE_DURATION_MAX_VALUE = 59_999L
