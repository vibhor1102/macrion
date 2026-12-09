/*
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
package io.github.vibhor1102.macrion.core.advanced.engine

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.display.config.DisplayConfigManager
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder

/** Internal boundary over Macrion's shared display configuration and MediaProjection capture. */
internal interface ScreenFrameSource {
    val displayConfig: DisplayConfig
    fun isDisplayRotationCurrent(): Boolean
    fun isCaptureAreaIncompatible(): Boolean
    fun isCaptureGeometryReady(): Boolean
    fun addDisplayGeometryListener(listener: (Context) -> Unit)
    fun removeDisplayGeometryListener(listener: (Context) -> Unit)

    suspend fun startProjection(
        resultCode: Int,
        data: Intent,
        stoppedListener: () -> Unit,
        onContentResize: () -> Unit,
        onContentVisibleAgain: () -> Unit,
    )

    suspend fun startScreenRecord(sourceDisplay: DisplayConfig): Boolean
    suspend fun validateScreenCapture(): Boolean
    suspend fun resizeDisplay(sourceDisplay: DisplayConfig)
    suspend fun acquireLatestBitmap(): Bitmap?
    suspend fun takeScreenshot(): Bitmap?
    suspend fun stopProjection()
}

internal class DisplayRecorderFrameSource(
    private val displayConfigManager: DisplayConfigManager,
    private val displayRecorder: DisplayRecorder,
) : ScreenFrameSource {
    override val displayConfig: DisplayConfig
        get() = displayConfigManager.displayConfig

    override fun isDisplayRotationCurrent(): Boolean =
        displayConfigManager.isDisplayRotationCurrent()

    override fun isCaptureAreaIncompatible(): Boolean =
        displayRecorder.isCaptureAreaIncompatible()

    override fun isCaptureGeometryReady(): Boolean =
        displayRecorder.isCaptureGeometryReady()

    override fun addDisplayGeometryListener(listener: (Context) -> Unit) {
        displayConfigManager.addDisplayGeometryListener(listener)
    }

    override fun removeDisplayGeometryListener(listener: (Context) -> Unit) {
        displayConfigManager.removeDisplayGeometryListener(listener)
    }

    override suspend fun startProjection(
        resultCode: Int,
        data: Intent,
        stoppedListener: () -> Unit,
        onContentResize: () -> Unit,
        onContentVisibleAgain: () -> Unit,
    ) {
        displayRecorder.startProjection(
            resultCode = resultCode,
            data = data,
            stoppedListener = stoppedListener,
            onContentResize = { onContentResize() },
            onContentVisibleAgain = onContentVisibleAgain,
        )
    }

    override suspend fun startScreenRecord(sourceDisplay: DisplayConfig): Boolean =
        displayRecorder.startScreenRecord(sourceDisplay)

    override suspend fun validateScreenCapture(): Boolean =
        displayRecorder.validateScreenCapture()

    override suspend fun resizeDisplay(sourceDisplay: DisplayConfig) {
        displayRecorder.resizeDisplay(sourceDisplay)
    }

    override suspend fun acquireLatestBitmap(): Bitmap? =
        displayRecorder.acquireLatestBitmap()

    override suspend fun takeScreenshot(): Bitmap? =
        displayRecorder.takeScreenshot()

    override suspend fun stopProjection() {
        displayRecorder.stopProjection()
    }
}
