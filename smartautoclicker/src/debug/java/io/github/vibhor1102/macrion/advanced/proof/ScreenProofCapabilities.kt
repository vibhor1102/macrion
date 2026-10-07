/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.NativeDetector
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Only the diagnostic target's image and a short tap inside its bounds are accepted. */
internal class ScreenProofCapabilities(
    private val recorder: DisplayRecorder,
    private val actions: AndroidActionExecutor,
    private val nativeDispatcher: CoroutineDispatcher,
    readyBitmap: Bitmap,
    doneBitmap: Bitmap,
    targetArea: Rect,
    displaySize: Point,
    private val ensureSessionUsable: () -> Unit,
) : PythonWorkerCapabilityExecutor {
    private val area = Rect(targetArea)
    private val dimensions = Point(displaySize)
    private val targets = mapOf(
        "ready" to checkNotNull(readyBitmap.copy(Bitmap.Config.ARGB_8888, false)),
        "done" to checkNotNull(doneBitmap.copy(Bitmap.Config.ARGB_8888, false)),
    )
    private val nativeMutex = Mutex()
    private val gestureMutex = Mutex()
    private var detector: ImageDetector? = null
    private var closed = false

    suspend fun initialize() = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            check(!closed) { "The diagnostic screen session has ended." }
            check(dimensions.x > 0 && dimensions.y > 0 && !area.isEmpty &&
                Rect(0, 0, dimensions.x, dimensions.y).contains(area)
            ) { "The diagnostic target is outside the captured display." }
            ensureSessionUsable()
            detector = checkNotNull(NativeDetector.newInstance()) { "The image detection engine is unavailable." }
                .also { it.init() }
        }
    }

    override suspend fun execute(operation: String, payload: String): String {
        val arguments = JSONObject(payload)
        return when (operation) {
            "detect_image" -> detect(arguments.getString("target"))
            "tap" -> tap(arguments.coordinate("x"), arguments.coordinate("y"))
            else -> throw IllegalArgumentException("Unsupported diagnostic operation: $operation")
        }
    }

    private suspend fun detect(targetName: String): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            currentCoroutineContext().ensureActive()
            ensureSessionUsable()
            check(!closed) { "The diagnostic screen session has ended." }
            val target = targets[targetName] ?: throw IllegalArgumentException("Unknown diagnostic target: $targetName")
            val activeDetector = checkNotNull(detector) { "The image detection engine is not ready." }
            val frame = checkNotNull(recorder.acquireLatestBitmap()) { "Screen capture did not provide a frame." }
            check(frame.width == dimensions.x && frame.height == dimensions.y) {
                "Capture geometry changed; start the screen proof again."
            }
            // The recorder reuses one mutable bitmap. No other acquisition runs while native holds its pixels.
            activeDetector.setScreenBitmap(frame, "advanced-screen-proof:$targetName")
            val result = try {
                activeDetector.detectImage(target, area.width(), area.height(), area, IMAGE_THRESHOLD)
            } finally {
                activeDetector.releaseScreenBitmap(frame)
            }
            currentCoroutineContext().ensureActive()
            ensureSessionUsable()
            JSONObject().put("match", if (result.isDetected) {
                check(area.contains(result.position.x, result.position.y)) {
                    "The image engine returned a position outside the diagnostic target."
                }
                JSONObject()
                    .put("x", result.position.x).put("y", result.position.y)
                    .put("frameWidth", frame.width).put("frameHeight", frame.height)
            } else JSONObject.NULL).toString()
        }
    }

    private suspend fun tap(x: Int, y: Int): String = gestureMutex.withLock {
        withContext(Dispatchers.Main.immediate) {
            val submittingContext = currentCoroutineContext()
            submittingContext.ensureActive()
            ensureSessionUsable()
            require(area.contains(x, y)) { "The tap is outside the diagnostic target." }
            val gesture = GestureDescription.Builder().addStroke(
                GestureDescription.StrokeDescription(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, 0L, TAP_DURATION_MS)
            ).build()
            // Cancellation cannot retract a stroke already submitted to Android. Keep the action lane
            // occupied until its real callback/deadline, then propagate cancellation to the requester.
            val completed = withContext(NonCancellable) {
                submittingContext.ensureActive()
                ensureSessionUsable()
                actions.dispatchGestureResult(gesture)
            }
            submittingContext.ensureActive()
            ensureSessionUsable()
            check(completed) { "Android did not complete the diagnostic tap." }
            JSONObject().put("completed", true).toString()
        }
    }

    suspend fun close() = withContext(NonCancellable + nativeDispatcher) {
        nativeMutex.withLock {
            if (closed) return@withLock
            closed = true
            detector?.close()
            detector = null
            targets.values.forEach(Bitmap::recycle)
        }
    }

    private fun JSONObject.coordinate(name: String): Int {
        val value = get(name) as? Number ?: throw IllegalArgumentException("$name must be an integer coordinate.")
        val number = value.toDouble()
        require(number.isFinite() && number >= Int.MIN_VALUE && number <= Int.MAX_VALUE && number % 1.0 == 0.0) {
            "$name must be an integer coordinate."
        }
        return number.toInt()
    }

    private companion object {
        const val TAP_DURATION_MS = 80L
        const val IMAGE_THRESHOLD = 5
    }
}
