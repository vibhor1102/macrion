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
import android.content.ActivityNotFoundException
import android.content.Intent
import android.util.AndroidRuntimeException
import android.util.Log
import android.widget.Toast

import io.github.vibhor1102.macrion.core.common.actions.gesture.GestureExecutor
import io.github.vibhor1102.macrion.core.common.actions.gesture.GestureDispatchResult
import io.github.vibhor1102.macrion.core.common.actions.gesture.GestureRetryPolicy
import io.github.vibhor1102.macrion.core.common.actions.model.ActionNotificationRequest
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult
import io.github.vibhor1102.macrion.core.common.actions.notification.NotificationRequestExecutor
import io.github.vibhor1102.macrion.core.common.actions.text.TextExecutor
import io.github.vibhor1102.macrion.core.common.actions.external.ExternalActionEventContract

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.PrintWriter
import java.lang.ref.WeakReference
import javax.inject.Inject
import javax.inject.Singleton


import io.github.vibhor1102.macrion.core.common.actions.sound.SoundExecutor
import io.github.vibhor1102.macrion.core.common.actions.screenshot.ScreenshotExecutor

@Singleton
internal class AndroidActionExecutorImpl @Inject constructor(
    private val gestureExecutor: GestureExecutor,
    private val notificationRequestExecutor: NotificationRequestExecutor,
    private val textExecutor: TextExecutor,
    private val soundExecutor: SoundExecutor,
    private val screenshotExecutor: ScreenshotExecutor,
) : AndroidActionExecutor {

    private data class Connection(
        val service: WeakReference<AccessibilityService>,
        val onGestureFailure: (AccessibilityService) -> Unit,
    )

    @Volatile private var connection: Connection? = null
    @Volatile private var intentFailureReported = false

    private val accessibilityService: AccessibilityService?
        get() = serviceFor(connection)

    private fun serviceFor(owner: Connection?): AccessibilityService? =
        owner?.service?.get() ?: run {
            Log.w(TAG, "Accessibility service is unavailable")
            null
        }

    override fun init(service: AccessibilityService, onGestureFailure: (AccessibilityService) -> Unit) {
        connection = null
        gestureExecutor.resetConnection()
        notificationRequestExecutor.init(service)
        connection = Connection(WeakReference(service), onGestureFailure)
    }

    override fun resetState() {
        // An old gesture can still return while Android is keeping the same accessibility service.
        connection = connection?.copy()
        intentFailureReported = false
        cleanup("reset gesture counters", gestureExecutor::clear)
        cleanup("clear action notifications", notificationRequestExecutor::clear)
        cleanup("stop action audio", soundExecutor::stopSound)
        cleanup("reset screenshot capture", screenshotExecutor::resetState)
    }

    override fun clear() {
        connection = null
        cleanup("reset the gesture connection", gestureExecutor::resetConnection)
        resetState()
    }

    private inline fun cleanup(description: String, action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            Log.w(TAG, "Could not $description", error)
        }
    }

    override suspend fun dispatchGesture(gestureDescription: GestureDescription) {
        dispatchGesture(gestureDescription) { true }
    }

    override suspend fun dispatchGesture(
        gestureDescription: GestureDescription,
        canDispatch: suspend () -> Boolean,
    ): Boolean = dispatchGestureWithPolicy(gestureDescription, GestureRetryPolicy.DEFAULT, canDispatch)

    override suspend fun dispatchGestureWithPolicy(
        gestureDescription: GestureDescription,
        retryPolicy: GestureRetryPolicy,
        canDispatch: suspend () -> Boolean,
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        val owner = connection
        val service = serviceFor(owner)
        val result = service?.let {
            gestureExecutor.dispatchGesture(it, gestureDescription, retryPolicy) {
                connection === owner && canDispatch() && connection === owner
            }
        }
        currentCoroutineContext().ensureActive()
        if (connection !== owner) throw CancellationException("Gesture belongs to a previous scenario or connection")
        if (result == GestureDispatchResult.SKIPPED) Log.d(TAG, "Skipped gesture after capture changed")
        if (result != GestureDispatchResult.COMPLETED && result != GestureDispatchResult.SKIPPED) {
            Log.w(TAG, "Pausing execution after unresolved gesture result: $result")
            if (service != null) owner?.onGestureFailure?.invoke(service)
            // Do not advance to later actions, and do not turn a user Stop into an automatic retry.
            throw CancellationException("Gesture did not complete: $result")
        }
        result == GestureDispatchResult.COMPLETED
    }

    override fun performGlobalAction(globalAction: Int): Boolean {
        val service = accessibilityService ?: return false

        return try {
            service.performGlobalAction(globalAction)
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: RuntimeException) {
            Log.w(TAG, "Can't execute global action.", ex)
            false
        }
    }

    override fun writeTextOnFocusedItem(text: String, validate: Boolean): Boolean {
        val service = accessibilityService ?: return false

        return textExecutor.writeText(service, text, validate)
    }

    override fun startActivity(intent: Intent) {
        val service = accessibilityService ?: return

        try {
            service.startActivity(intent)
            return
        } catch (anfe: ActivityNotFoundException) {
            Log.w(TAG, "Can't start activity, it is not found.", anfe)
        } catch (arex: AndroidRuntimeException) {
            Log.w(TAG, "Can't start activity, Intent is invalid: $intent", arex)
        } catch (iaex: IllegalArgumentException) {
            Log.w(TAG, "Can't start activity, Intent contains invalid arguments: $intent", iaex)
        } catch (secEx: SecurityException) {
            Log.w(TAG, "Can't start activity with intent $intent, permission is denied by the system", secEx)
        } catch (npe: NullPointerException) {
            Log.w(TAG, "Can't start activity with intent $intent, intent is invalid", npe)
        }

        reportIntentFailure(service)
    }

    private fun reportIntentFailure(service: AccessibilityService) {
        if (intentFailureReported) return
        intentFailureReported = true
        Toast.makeText(service, R.string.toast_intent_action_failed, Toast.LENGTH_LONG).show()
    }

    override fun sendBroadcast(intent: Intent) {
        val service = accessibilityService ?: return

        try {
            service.sendBroadcast(intent)
        } catch (iaex: IllegalArgumentException) {
            Log.w(TAG, "Can't send broadcast, Intent is invalid: $intent", iaex)
            reportIntentFailure(service)
        } catch (secEx: SecurityException) {
            Log.w(TAG, "Can't send broadcast, permission is denied by the system", secEx)
            reportIntentFailure(service)
        }
    }

    override fun postNotification(notificationRequest: ActionNotificationRequest) {
        accessibilityService ?: return // No need for service here, but init state is bound to it
        notificationRequestExecutor.postNotification(notificationRequest)
    }

    override fun fireExternalAction(externalActionName: String) {
        val service = accessibilityService ?: return

        try {
            service.sendBroadcast(ExternalActionEventContract.createRequestQueryIntent(externalActionName))
        } catch (iaex: IllegalArgumentException) {
            Log.w(TAG, "Can't fire external action, Intent is invalid.", iaex)
        }
    }

    override suspend fun playSound(soundUri: String) {
        soundExecutor.playSound(soundUri)
    }

    override suspend fun captureScreenshot(folderUri: String?, folderName: String?): ScreenshotCaptureResult {
        return screenshotExecutor.captureScreenshot(folderUri)
    }

    override fun dump(writer: PrintWriter, prefix: CharSequence) {
        gestureExecutor.dump(writer, prefix)
    }
}

private const val TAG = "ServiceActionExecutor"
