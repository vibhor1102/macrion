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
import android.content.ActivityNotFoundException
import android.content.Intent
import android.util.AndroidRuntimeException
import android.util.Log
import android.widget.Toast

import io.github.vibhor1102.macrion.core.common.actions.gesture.GestureExecutor
import io.github.vibhor1102.macrion.core.common.actions.model.ActionNotificationRequest
import io.github.vibhor1102.macrion.core.common.actions.notification.NotificationRequestExecutor
import io.github.vibhor1102.macrion.core.common.actions.text.TextExecutor
import io.github.vibhor1102.macrion.core.common.actions.external.ExternalActionEventContract

import kotlinx.coroutines.delay
import java.io.PrintWriter
import java.lang.ref.WeakReference
import javax.inject.Inject
import javax.inject.Singleton


import io.github.vibhor1102.macrion.core.common.actions.sound.SoundExecutor
import io.github.vibhor1102.macrion.core.common.actions.screenshot.ScreenshotExecutor
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult

@Singleton
internal class AndroidActionExecutorImpl @Inject constructor(
    private val gestureExecutor: GestureExecutor,
    private val notificationRequestExecutor: NotificationRequestExecutor,
    private val textExecutor: TextExecutor,
    private val soundExecutor: SoundExecutor,
    private val screenshotExecutor: ScreenshotExecutor,
) : AndroidActionExecutor {

    /** Keep the service in a week reference to avoid potential leak. */
    private var accessibilityServiceRef: WeakReference<AccessibilityService>? = null
    private val accessibilityService: AccessibilityService?
        get() {
            val ref = accessibilityServiceRef ?: let {
                Log.w(TAG, "Can't get accessibility service, init has not been called")
                return null
            }
            return ref.get() ?: let {
                Log.w(TAG, "Can't get accessibility service, it has been destroyed")
                null
            }
        }

    override fun init(service: AccessibilityService) {
        accessibilityServiceRef = WeakReference(service)
        notificationRequestExecutor.init(service)
    }

    override fun resetState() {
        gestureExecutor.clear()
        notificationRequestExecutor.clear()
        soundExecutor.stopSound()
        screenshotExecutor.resetState()
    }

    override fun clear() {
        resetState()
        soundExecutor.clear()
        accessibilityServiceRef = null
    }

    override suspend fun dispatchGesture(gestureDescription: GestureDescription) {
        val service = accessibilityService ?: return

        if (!gestureExecutor.dispatchGesture(service, gestureDescription)) {
            Log.w(TAG, "System did not execute the gesture properly, delaying processing to avoid spamming slow system")
            delay(500)
        }
    }

    override suspend fun dispatchGestureResult(gestureDescription: GestureDescription): Boolean {
        val service = accessibilityService ?: return false
        return gestureExecutor.dispatchGesture(service, gestureDescription)
    }

    override fun performGlobalAction(globalAction: Int): Boolean {
        val service = accessibilityService ?: return false

        return try {
            service.performGlobalAction(globalAction)
        } catch (ex: Exception) {
            Log.w(TAG, "Can't execute global action.", ex)
            false
        }
    }

    override fun writeTextOnFocusedItem(text: String, validate: Boolean): Boolean {
        val service = accessibilityService ?: return false

        return textExecutor.writeText(service, text, validate)
    }

    override fun copyToClipboard(text: String): Boolean {
        val service = accessibilityService ?: return false
        return textExecutor.copyToClipboard(service, text)
    }

    override fun clearClipboard(): Boolean {
        val service = accessibilityService ?: return false
        return textExecutor.clearClipboard(service)
    }

    override fun pasteClipboard(text: String?): Boolean {
        val service = accessibilityService ?: return false
        return textExecutor.pasteClipboard(service, text)
    }

    override fun showToast(message: String): Boolean {
        val service = accessibilityService ?: return false
        return try {
            Toast.makeText(service.applicationContext, message, Toast.LENGTH_SHORT).show()
            true
        } catch (error: Exception) {
            Log.w(TAG, "Can't show toast.", error)
            false
        }
    }

    override fun startActivity(intent: Intent) {
        val service = accessibilityService ?: return

        try {
            service.startActivity(intent)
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
    }

    override fun sendBroadcast(intent: Intent) {
        val service = accessibilityService ?: return

        try {
            service.sendBroadcast(intent)
        } catch (iaex: IllegalArgumentException) {
            Log.w(TAG, "Can't send broadcast, Intent is invalid: $intent", iaex)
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

    override fun playSound(soundUri: String) {
        soundExecutor.playSound(soundUri)
    }

    override suspend fun captureScreenshot(folderUri: String?, folderName: String?): ScreenshotCaptureResult {
        return screenshotExecutor.captureScreenshot(folderUri, folderName)
    }

    override fun dump(writer: PrintWriter, prefix: CharSequence) {
        gestureExecutor.dump(writer, prefix)
    }
}

private const val TAG = "ServiceActionExecutor"
