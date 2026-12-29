/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.ui.compose.overlay

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.unit.dp

import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.ui.R
import io.github.vibhor1102.macrion.core.ui.views.gesturerecord.RecordedGesture
import kotlinx.coroutines.CancellationException

private const val SWIPE_MIN_DISTANCE_PX = 40f
/**
 * Pure Compose overlay that intercepts touch gestures for recording and draws the display border.
 */
@Composable
fun GestureRecordOverlay(
    displayConfig: DisplayConfig,
    isRecording: Boolean,
    onGestureCaptured: (gesture: RecordedGesture?, isFinished: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    swipeMinDistancePx: Float = SWIPE_MIN_DISTANCE_PX,
    borderColor: Color = colorResource(R.color.overlayGestureRecorder),
    borderThicknessPx: Float = with(LocalDensity.current) {
        dimensionResource(R.dimen.overlay_gesture_recorder_thickness).toPx()
    },
) {
    val fittingTolerancePx = with(LocalDensity.current) { 4.dp.toPx() }
    val reportGesture = rememberUpdatedState(onGestureCaptured)
    val width = displayConfig.sizePx.x.toFloat()
    val height = displayConfig.sizePx.y.toFloat()
    Canvas(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(isRecording, width, height, displayConfig.rotation, swipeMinDistancePx, fittingTolerancePx) {
                if (!isRecording) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val session = GestureRecordingSession(
                        startTime = down.uptimeMillis,
                        width = width,
                        height = height,
                        swipeMinDistancePx = swipeMinDistancePx,
                        fittingTolerancePx = fittingTolerancePx,
                    )
                    session.update(down.id.value, down.position.x, down.position.y, down.uptimeMillis, true)
                    down.consume()
                    val result = try {
                        recordGesture(session) { progress -> reportGesture.value(progress, false) }
                    } catch (cancelled: CancellationException) {
                        // Display changes invalidate the coordinates of an in-progress gesture.
                        reportGesture.value(null, true)
                        throw cancelled
                    }
                    reportGesture.value(result, true)
                }
            },
    ) {
        if (isRecording) {
            drawDisplayBorder(
                displayConfig = displayConfig,
                color = borderColor,
                thicknessPx = borderThicknessPx,
            )
        }
    }
}

private suspend fun AwaitPointerEventScope.recordGesture(
    session: GestureRecordingSession,
    onProgress: (RecordedGesture) -> Unit,
): RecordedGesture? {
    while (true) {
        onProgress(session.gesture(finished = false))
        // The pointer-scope timeout also fires while a finger is held motionless.
        val event = withTimeoutOrNull(session.remainingTime(SystemClock.uptimeMillis())) {
            awaitPointerEvent()
        }
        if (event == null || event.changes.any { session.isExpired(it.uptimeMillis) }) {
            session.finishAtDeadline()
            return session.gesture(finished = true)
        }

        var accepted = true
        for (change in event.changes) {
            if (!session.update(change.id.value, change.position.x, change.position.y, change.uptimeMillis, change.pressed)) {
                accepted = false
            }
            change.consume()
        }
        // Never save a partial gesture when the platform stroke limit is exceeded.
        if (!accepted) return null
        if (event.changes.none { it.pressed }) return session.gesture(finished = true)
    }
}
