/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen

import android.graphics.Bitmap
import android.util.Log
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.display.recorder.ScreenCaptureException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Capture off the UI thread and transfer the bitmap only once the editor can receive it. */
internal suspend fun DisplayRecorder.captureForEditor(ioDispatcher: CoroutineDispatcher): Bitmap? {
    // Wait for the capture toolbar to hide before reading the frame.
    delay(200)
    var unclaimed: Bitmap? = null
    try {
        withContext(ioDispatcher) {
            unclaimed = takeScreenshot()
        }
        currentCoroutineContext().ensureActive()
        val screenshot = unclaimed
        unclaimed = null
        return screenshot
    } catch (error: ScreenCaptureException) {
        Log.w(TAG, "Could not capture a screenshot", error)
        return null
    } finally {
        unclaimed?.recycle()
    }
}

private const val TAG = "EditorScreenshot"
