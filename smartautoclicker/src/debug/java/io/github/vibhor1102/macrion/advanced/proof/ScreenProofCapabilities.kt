/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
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

/** Owned image targets are searched only within the controlled diagnostic screen's tap bounds. */
internal class ScreenProofCapabilities(
    private val recorder: DisplayRecorder,
    private val actions: AndroidActionExecutor,
    private val nativeDispatcher: CoroutineDispatcher,
    readyBitmap: Bitmap,
    doneBitmap: Bitmap,
    targetArea: Rect,
    displaySize: Point,
    ownedImageTargets: List<AdvancedImageTarget>? = null,
    private val settingReader: (suspend (String) -> AdvancedSettingValue)? = null,
    private val ensureSessionUsable: () -> Unit,
) : PythonWorkerCapabilityExecutor {
    private val area = Rect(targetArea)
    private val dimensions = Point(displaySize)
    private val targets = mutableMapOf<String, Bitmap>()
    private val encodedTargets = ownedImageTargets?.associate { it.id to it.encodedImage.copyOf() }
    private val targetThresholds = ownedImageTargets?.associate { it.id to it.threshold }
        ?: mapOf("ready" to AdvancedImageTarget.DEFAULT_THRESHOLD, "done" to AdvancedImageTarget.DEFAULT_THRESHOLD)
    private val nativeMutex = Mutex()
    private val gestureMutex = Mutex()
    private var detector: ImageDetector? = null
    private var closed = false

    init {
        if (ownedImageTargets == null) {
            try {
                targets["ready"] = checkNotNull(readyBitmap.copy(Bitmap.Config.ARGB_8888, false))
                targets["done"] = checkNotNull(doneBitmap.copy(Bitmap.Config.ARGB_8888, false))
            } catch (error: Exception) {
                targets.values.forEach(Bitmap::recycle)
                throw error
            }
        } else {
            require(ownedImageTargets.map { it.id }.distinct().size == ownedImageTargets.size) {
                "The macro has duplicate image target IDs."
            }
        }
    }

    suspend fun initialize() = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            check(!closed) { "The diagnostic screen session has ended." }
            check(dimensions.x > 0 && dimensions.y > 0 && !area.isEmpty &&
                Rect(0, 0, dimensions.x, dimensions.y).contains(area)
            ) { "The diagnostic target is outside the captured display." }
            ensureSessionUsable()
            decodeOwnedTargets()
            detector = checkNotNull(NativeDetector.newInstance()) { "The image detection engine is unavailable." }
            checkNotNull(detector).init()
        }
    }

    override suspend fun execute(operation: String, payload: String): String {
        val arguments = JSONObject(payload)
        return when (operation) {
            "detect_image" -> detect(arguments.getString("target"), arguments)
            "tap" -> tap(arguments.coordinate("x"), arguments.coordinate("y"))
            "read_setting" -> readSetting(arguments.getString("key"))
            else -> throw IllegalArgumentException("Unsupported diagnostic operation: $operation")
        }
    }

    /** Decode once before the worker starts. Bad assets are errors, never absent screen matches. */
    private fun decodeOwnedTargets() {
        var decodedPixels = 0L
        encodedTargets?.forEach { (id, bytes) ->
            ensureSessionUsable()
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val pixels = bounds.outWidth.toLong() * bounds.outHeight.toLong()
            require(bounds.outWidth > 0 && bounds.outHeight > 0 && pixels in 1L..MAX_TARGET_PIXELS) {
                "The image asset for '$id' is invalid or too large."
            }
            decodedPixels += pixels
            require(decodedPixels <= MAX_TOTAL_TARGET_PIXELS) { "The macro's decoded image assets are too large." }
            targets[id] = checkNotNull(BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 },
            )) { "The image asset for '$id' could not be decoded." }
        }
    }

    private suspend fun readSetting(key: String): String = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        ensureSessionUsable()
        check(!closed) { "The diagnostic screen session has ended." }
        val reader = checkNotNull(settingReader) { "This proof has no declared macro settings." }
        val value = reader(key)
        currentCoroutineContext().ensureActive()
        ensureSessionUsable()
        JSONObject().put("value", value.asScreenProofJsonValue()).toString()
    }

    private suspend fun detect(targetName: String, arguments: JSONObject): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            currentCoroutineContext().ensureActive()
            ensureSessionUsable()
            check(!closed) { "The diagnostic screen session has ended." }
            val target = targets[targetName] ?: throw IllegalArgumentException("Unknown diagnostic target: $targetName")
            val threshold = resolveScreenProofImageThreshold(arguments, targetThresholds.getValue(targetName))
            val activeDetector = checkNotNull(detector) { "The image detection engine is not ready." }
            val frame = checkNotNull(recorder.acquireLatestBitmap()) { "Screen capture did not provide a frame." }
            check(frame.width == dimensions.x && frame.height == dimensions.y) {
                "Capture geometry changed; start the screen proof again."
            }
            // The recorder reuses one mutable bitmap. No other acquisition runs while native holds its pixels.
            activeDetector.setScreenBitmap(frame, "advanced-screen-proof:$targetName")
            val result = try {
                activeDetector.detectImage(target, area.width(), area.height(), area, threshold)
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
                    .put("threshold", threshold)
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
        const val MAX_TARGET_PIXELS = 4L * 1024 * 1024
        const val MAX_TOTAL_TARGET_PIXELS = 8L * 1024 * 1024
    }
}

/** Omitted options inherit from this Play's owned target; malformed overrides are execution errors. */
internal fun resolveScreenProofImageThreshold(arguments: JSONObject, defaultThreshold: Int): Int {
    val threshold = if (!arguments.has("threshold")) defaultThreshold.toLong() else {
        val value = arguments.get("threshold")
        require(value is Int || value is Long) { "An image threshold must be a whole number." }
        (value as Number).toLong()
    }
    require(threshold in AdvancedImageTarget.MIN_THRESHOLD.toLong()..AdvancedImageTarget.MAX_THRESHOLD.toLong()) {
        "An image threshold must be from ${AdvancedImageTarget.MIN_THRESHOLD} to ${AdvancedImageTarget.MAX_THRESHOLD} percent."
    }
    return threshold.toInt()
}

internal fun AdvancedSettingValue.asScreenProofJsonValue(): Any = when (this) {
    is AdvancedSettingValue.BooleanValue -> value
    is AdvancedSettingValue.IntegerValue -> value
    is AdvancedSettingValue.DecimalValue -> value.also { require(it.isFinite()) { "A macro setting number must be finite." } }
    is AdvancedSettingValue.TextValue -> value
}
