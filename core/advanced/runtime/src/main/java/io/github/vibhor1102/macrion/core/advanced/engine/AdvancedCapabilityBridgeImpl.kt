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

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.view.Surface
import androidx.annotation.Keep
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedStopReason
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedTemplateProvider
import io.github.vibhor1102.macrion.core.advanced.project.AdvancedProjectPaths
import io.github.vibhor1102.macrion.core.advanced.runtime.AdvancedCapabilityBridge
import io.github.vibhor1102.macrion.core.base.extensions.safeLineTo
import io.github.vibhor1102.macrion.core.base.extensions.safeMoveTo
import io.github.vibhor1102.macrion.core.base.gesture.MAX_TOUCH_DURATION_MS
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.common.actions.gesture.CombinedGestureBuilder
import io.github.vibhor1102.macrion.core.common.actions.gesture.buildClickGesture
import io.github.vibhor1102.macrion.core.common.actions.gesture.buildSwipeGesture
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.NumberFormatType
import io.github.vibhor1102.macrion.core.detection.OcrCandidateBox
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.OCRModelsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Kotlin-owned capability bridge for one Advanced script session.
 * All screen acquisition and native detection run sequentially on [detectorDispatcher],
 * while gesture dispatch delegates to [AndroidActionExecutor] with live session checks.
 */
@Keep
internal class AdvancedCapabilityBridgeImpl(
    private val sessionScope: CoroutineScope,
    private val detectorDispatcher: CoroutineDispatcher,
    private val screenSource: ScreenFrameSource,
    private val actionExecutor: AndroidActionExecutor,
    private val imageDetector: ImageDetector,
    private val templateProvider: AdvancedTemplateProvider,
    private val ocrModelsRepository: OCRModelsRepository? = null,
    private val isStopped: AtomicBoolean,
    private val stopReasonProvider: () -> AdvancedStopReason?,
    private val geometryGeneration: AtomicLong = AtomicLong(0),
    private val onActivityRecorded: () -> Unit = {},
    private val onRoutineStarted: () -> Unit = {},
    private val onRoutineFinished: () -> Unit = {},
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val dataDir: File? = null,
    private val logDir: File? = null,
    private val packageManager: PackageManager? = null,
    private val onCleanupStarted: () -> Unit = {},
    private val onCleanupFinished: () -> Unit = {},
) : AdvancedCapabilityBridge {

    private class RetainedFrame(
        val bitmap: Bitmap,
        val geometryGen: Long,
        var useCount: Int = 0,
        var pendingRecycle: Boolean = false,
    )

    private val frameLock = Any()
    private val retainedFrames = LinkedHashMap<String, RetainedFrame>()
    private val frameCounter = AtomicLong()
    private val savedFrameCounter = AtomicLong()
    private val saveLock = Any()
    private val templateCacheLock = Any()
    private val templateCache = LinkedHashMap<String, Bitmap>(16, 0.75f, true)
    private val pendingCapabilitiesLock = Any()
    private val pendingCapabilities = HashSet<CompletableDeferred<*>>()
    private val ocrLock = Any()
    private val loadedOcrAlphabets = HashSet<OCRAlphabet>()

    @Volatile var peakRetainedFrames: Int = 0
        private set
    @Volatile var firstFrameTimestampMs: Long? = null
        private set
    private val captureCount = AtomicLong()

    private class RunStoppedException(val reason: AdvancedStopReason) : RuntimeException(reason.wireName)
    private class InvalidArgumentException(message: String) : IllegalArgumentException(message)

    fun totalCaptures(): Long = captureCount.get()

    private fun isSessionUsable(): Boolean = !isStopped.get() && sessionScope.isActive

    private fun canDispatchTouch(): Boolean =
        isSessionUsable() &&
            screenSource.isDisplayRotationCurrent() &&
            screenSource.isCaptureGeometryReady() &&
            !screenSource.isCaptureAreaIncompatible()

    private inline fun envelope(block: () -> Any?): String {
        return try {
            if (!isSessionUsable()) {
                return stoppedEnvelope(stopReasonProvider() ?: AdvancedStopReason.USER_STOP)
            }
            val data = block()
            JSONObject().apply {
                put("ok", true)
                put("data", data)
            }.toString()
        } catch (stopped: RunStoppedException) {
            stoppedEnvelope(stopped.reason)
        } catch (invalid: InvalidArgumentException) {
            errorEnvelope("invalid_argument", invalid.message ?: "Invalid argument")
        } catch (error: Exception) {
            if (!isSessionUsable()) {
                stoppedEnvelope(stopReasonProvider() ?: AdvancedStopReason.USER_STOP)
            } else {
                errorEnvelope("capability_error", error.message ?: error.javaClass.simpleName)
            }
        }
    }

    private fun stoppedEnvelope(reason: AdvancedStopReason): String =
        JSONObject().apply {
            put("ok", false)
            put("status", "stopped")
            put("message", reason.wireName)
        }.toString()

    private fun errorEnvelope(code: String, message: String): String =
        JSONObject().apply {
            put("ok", false)
            put("status", "error")
            put("code", code)
            put("message", message)
        }.toString()

    internal fun cancelPendingCapabilities(reason: AdvancedStopReason) {
        val stopError = CancellationException("Stopped: ${reason.wireName}")
        val pending = synchronized(pendingCapabilitiesLock) {
            pendingCapabilities.toList().also { pendingCapabilities.clear() }
        }
        pending.forEach { it.cancel(stopError) }
    }

    private fun <T> awaitCapability(timeoutMs: Long, block: suspend () -> T): T {
        if (!isSessionUsable()) {
            throw RunStoppedException(stopReasonProvider() ?: AdvancedStopReason.USER_STOP)
        }
        val deferred = CompletableDeferred<T>()
        synchronized(pendingCapabilitiesLock) {
            pendingCapabilities.add(deferred)
        }
        if (!isSessionUsable()) {
            synchronized(pendingCapabilitiesLock) {
                pendingCapabilities.remove(deferred)
            }
            throw RunStoppedException(stopReasonProvider() ?: AdvancedStopReason.USER_STOP)
        }
        val job = sessionScope.launch {
            try {
                ensureSessionActiveInCoroutine()
                deferred.complete(block())
            } catch (cancelled: CancellationException) {
                deferred.cancel(cancelled)
                throw cancelled
            } catch (error: Throwable) {
                deferred.completeExceptionally(error)
            }
        }
        job.invokeOnCompletion { cause ->
            if (!deferred.isCompleted) {
                deferred.cancel(cause as? CancellationException)
            }
        }
        return try {
            runBlocking {
                withTimeout(timeoutMs) {
                    deferred.await()
                }
            }
        } catch (timeout: TimeoutCancellationException) {
            job.cancel()
            throw timeout
        } catch (cancelled: CancellationException) {
            job.cancel()
            throw RunStoppedException(stopReasonProvider() ?: AdvancedStopReason.USER_STOP)
        } catch (interrupted: InterruptedException) {
            job.cancel()
            Thread.currentThread().interrupt()
            throw RunStoppedException(stopReasonProvider() ?: AdvancedStopReason.USER_STOP)
        } finally {
            synchronized(pendingCapabilitiesLock) {
                pendingCapabilities.remove(deferred)
            }
        }
    }

    private fun acquireRetainedFrame(frameId: String): RetainedFrame? =
        synchronized(frameLock) {
            val entry = retainedFrames[frameId] ?: return@synchronized null
            if (entry.pendingRecycle || entry.bitmap.isRecycled) return@synchronized null
            entry.useCount++
            entry
        }

    private fun releaseRetainedFrameUse(entry: RetainedFrame) {
        val shouldRecycle = synchronized(frameLock) {
            entry.useCount = (entry.useCount - 1).coerceAtLeast(0)
            entry.pendingRecycle && entry.useCount == 0 && !entry.bitmap.isRecycled
        }
        if (shouldRecycle) entry.bitmap.recycle()
    }

    @Keep
    override fun getScreenInfoJson(): String = envelope {
        val config = screenSource.displayConfig
        if (config.sizePx.x <= 0 || config.sizePx.y <= 0) {
            throw IllegalStateException("Display dimensions are unavailable")
        }
        JSONObject().apply {
            put("width", config.sizePx.x)
            put("height", config.sizePx.y)
            put("rotation", config.toRotationDegrees())
            if (config.safeInsetTopPx > 0) {
                put("cutoutInsets", JSONObject().apply {
                    put("left", 0)
                    put("top", config.safeInsetTopPx)
                    put("right", 0)
                    put("bottom", 0)
                })
            }
        }
    }

    @Keep
    override fun captureFrameJson(): String = envelope {
        awaitCapability(CAPTURE_TIMEOUT_MS) {
            withContext(detectorDispatcher) {
                ensureSessionActiveInCoroutine()
                val captureGeoGen = geometryGeneration.get()
                val bitmap = screenSource.takeScreenshot()
                    ?: throw IllegalStateException("Screen capture returned no frame")
                try {
                    ensureSessionActiveInCoroutine()
                    recordCaptureTimestamp()
                    val frameId = "frame-${frameCounter.incrementAndGet()}"
                    val retained = synchronized(frameLock) {
                        if (isStopped.get() || retainedFrames.size >= MAX_RETAINED_FRAMES) {
                            false
                        } else {
                            retainedFrames[frameId] = RetainedFrame(bitmap, captureGeoGen)
                            if (retainedFrames.size > peakRetainedFrames) {
                                peakRetainedFrames = retainedFrames.size
                            }
                            true
                        }
                    }
                    if (!retained) {
                        bitmap.recycle()
                        if (isStopped.get()) {
                            throw RunStoppedException(stopReasonProvider() ?: AdvancedStopReason.USER_STOP)
                        }
                        throw IllegalStateException("Too many retained frames ($MAX_RETAINED_FRAMES max); close frames after use")
                    }
                    onActivityRecorded()
                    JSONObject().apply {
                        put("frameId", frameId)
                        put("width", bitmap.width)
                        put("height", bitmap.height)
                    }
                } catch (error: Throwable) {
                    val ownsBitmap = synchronized(frameLock) {
                        retainedFrames.values.none { it.bitmap === bitmap }
                    }
                    if (ownsBitmap && !bitmap.isRecycled) bitmap.recycle()
                    throw error
                }
            }
        }
    }

    @Keep
    override fun releaseFrame(frameId: String): Boolean {
        var shouldRecycle = false
        val entry = synchronized(frameLock) {
            val removed = retainedFrames.remove(frameId) ?: return false
            removed.pendingRecycle = true
            shouldRecycle = removed.useCount == 0 && !removed.bitmap.isRecycled
            removed
        }
        if (shouldRecycle) entry.bitmap.recycle()
        return true
    }

    @Keep
    override fun findImageJson(requestJson: String): String = envelope {
        val request = JSONObject(requestJson)
        val frameId = request.optString("frameId").takeIf { !request.isNull("frameId") && it.isNotEmpty() }
        val parsed = parseImageRequest(request)
        val results = executeImageQueries(frameId, stopOnFirst = true, requests = listOf(parsed))
        results.getJSONObject(0)
    }

    @Keep
    override fun findImagesJson(requestJson: String): String = envelope {
        val request = JSONObject(requestJson)
        val frameId = request.optString("frameId").takeIf { !request.isNull("frameId") && it.isNotEmpty() }
        val stopOnFirst = request.optBoolean("stopOnFirst", false)
        val requestsArray = request.optJSONArray("requests")
            ?: throw InvalidArgumentException("Batch query requires a 'requests' array")
        val count = requestsArray.length()
        if (count !in 1..MAX_BATCH_QUERIES) {
            throw InvalidArgumentException("Batch query requires 1 to $MAX_BATCH_QUERIES template checks")
        }
        val parsed = ArrayList<ParsedImageRequest>(count)
        for (i in 0 until count) {
            val item = requestsArray.optJSONObject(i)
                ?: throw InvalidArgumentException("Batch query item at index $i must be an object")
            parsed.add(parseImageRequest(item))
        }
        val results = executeImageQueries(frameId, stopOnFirst = stopOnFirst, requests = parsed)
        JSONObject().put("results", results)
    }

    private data class ParsedImageRequest(
        val templateName: String,
        val templateBitmap: Bitmap,
        val similarity: Double,
        val scale: Double,
        val offsetX: Int,
        val offsetY: Int,
        val regionObj: JSONObject?,
    )

    private fun parseImageRequest(request: JSONObject): ParsedImageRequest {
        val templateName = request.optString("template")
        if (templateName.isBlank()) throw InvalidArgumentException("Template name is required")
        val similarity = request.optDouble("similarity", 0.85)
        if (!similarity.isFinite() || similarity <= 0.0 || similarity > 1.0) {
            throw InvalidArgumentException("Similarity must be in (0.0, 1.0]")
        }
        val scale = request.optDouble("scale", 1.0)
        if (!scale.isFinite() || scale <= 0.0) {
            throw InvalidArgumentException("Scale must be positive")
        }
        val offsetX = request.optInt("offsetX", 0)
        val offsetY = request.optInt("offsetY", 0)
        val regionObj = request.optJSONObject("region")
        val templateBitmap = loadTemplateBitmap(templateName)
            ?: throw InvalidArgumentException("Unknown template: $templateName")
        return ParsedImageRequest(
            templateName = templateName,
            templateBitmap = templateBitmap,
            similarity = similarity,
            scale = scale,
            offsetX = offsetX,
            offsetY = offsetY,
            regionObj = regionObj,
        )
    }

    @Keep
    override fun findColorJson(requestJson: String): String = envelope {
        val request = JSONObject(requestJson)
        val frameId = request.optString("frameId").takeIf { !request.isNull("frameId") && it.isNotEmpty() }
        val regionObj = request.optJSONObject("region")
            ?: throw InvalidArgumentException("Color detection requires an explicit detection region")
        if (!request.has("color") || request.isNull("color")) {
            throw InvalidArgumentException("Color value is required")
        }
        val color = request.getInt("color")
        val threshold = request.optInt("threshold", 10)
        if (threshold !in 0..100) {
            throw InvalidArgumentException("Color tolerance must be in 0..100")
        }
        val offsetX = request.optInt("offsetX", 0)
        val offsetY = request.optInt("offsetY", 0)

        withLockedScreenBitmap(
            frameId = frameId,
            timeoutMs = CAPTURE_TIMEOUT_MS,
            prepareOnBitmap = { screenBitmap ->
                parseDetectionArea(regionObj, screenBitmap.width, screenBitmap.height)
            },
        ) { screenBitmap, area, matchGeoGen, _ ->
            ensureSessionActiveInCoroutine()
            val result = imageDetector.detectColor(
                conditionColor = color,
                detectionArea = area,
                threshold = threshold,
            )
            if (!result.isDetected) {
                JSONObject().put("found", false)
            } else {
                buildAreaMatchJson(
                    result = result,
                    screenWidth = screenBitmap.width,
                    screenHeight = screenBitmap.height,
                    offsetX = offsetX,
                    offsetY = offsetY,
                    matchGeoGen = matchGeoGen,
                ).put("score", result.confidenceRate.coerceIn(0.0, 1.0))
            }
        }
    }

    @Keep
    override fun findTextJson(requestJson: String): String = envelope {
        val request = JSONObject(requestJson)
        val frameId = request.optString("frameId").takeIf { !request.isNull("frameId") && it.isNotEmpty() }
        val regionObj = request.optJSONObject("region")
            ?: throw InvalidArgumentException("Text OCR requires an explicit detection region")
        val readOnly = request.optBoolean("readOnly", false)
        val queryText = request.optString("text", "")
        if (!readOnly && (queryText.isBlank() || queryText.length > MAX_OCR_QUERY_LENGTH)) {
            throw InvalidArgumentException("Text query must be 1..$MAX_OCR_QUERY_LENGTH non-blank characters")
        }
        val similarity = request.optDouble("similarity", 0.85)
        if (!similarity.isFinite() || similarity <= 0.0 || similarity > 1.0) {
            throw InvalidArgumentException("Similarity must be in (0.0, 1.0]")
        }
        val alphabet = parseOcrAlphabet(request.optString("alphabet", OCRAlphabet.LATIN.name))
        val offsetX = request.optInt("offsetX", 0)
        val offsetY = request.optInt("offsetY", 0)
        val threshold = (similarity * 100.0).roundToInt().coerceIn(1, 100)

        var pendingModels: Pair<String, Map<String, String>>? = null
        withLockedScreenBitmap(
            frameId = frameId,
            timeoutMs = OCR_CAPABILITY_TIMEOUT_MS,
            prepareBeforeLock = { pendingModels = resolvePendingOcrModels(alphabet) },
            prepareOnBitmap = { screenBitmap ->
                val area = parseDetectionArea(regionObj, screenBitmap.width, screenBitmap.height)
                pendingModels?.let { (detectPath, recPaths) ->
                    ensureOcrLoadedOnDetectorThread(detectPath, recPaths)
                }
                area
            },
        ) { screenBitmap, area, matchGeoGen, _ ->
            val screenWidth = screenBitmap.width
            val screenHeight = screenBitmap.height
            ensureSessionActiveInCoroutine()
            val result = imageDetector.detectText(
                conditionText = if (readOnly) "" else queryText,
                recognitionModelId = alphabet.name,
                detectionArea = area,
                threshold = threshold,
            )
            val candidatesJson = buildOcrCandidatesJson(
                candidates = result.ocrCandidates,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                offsetX = offsetX,
                offsetY = offsetY,
                matchGeoGen = matchGeoGen,
            )
            val recognizedText = result.recognizedText.orEmpty()
            val bestCandidate = result.ocrCandidates.maxByOrNull { it.recognitionConfidence }
            val matched = if (readOnly) {
                result.ocrCandidates.isNotEmpty() || recognizedText.isNotEmpty()
            } else {
                result.isDetected
            }
            JSONObject().apply {
                put("found", matched)
                put("text", recognizedText)
                put("candidates", candidatesJson)
                if (matched) {
                    val rawScore = if (readOnly) {
                        bestCandidate?.recognitionConfidence ?: 0.0
                    } else {
                        result.confidenceRate
                    }
                    put("score", rawScore.coerceIn(0.0, 1.0))
                    val box = if (readOnly && bestCandidate != null) {
                        bestCandidate.bounds
                    } else if (result.size.x > 0 && result.size.y > 0) {
                        rectFromCenter(result.position, result.size, screenWidth, screenHeight)
                    } else {
                        area
                    }
                    putRectAndTapPayload(this, box, screenWidth, screenHeight, offsetX, offsetY, matchGeoGen)
                }
            }
        }
    }

    @Keep
    override fun findNumberJson(requestJson: String): String = envelope {
        val request = JSONObject(requestJson)
        val frameId = request.optString("frameId").takeIf { !request.isNull("frameId") && it.isNotEmpty() }
        val regionObj = request.optJSONObject("region")
            ?: throw InvalidArgumentException("Number OCR requires an explicit detection region")
        val minConfidence = request.optDouble("minConfidence", 0.80)
        if (!minConfidence.isFinite() || minConfidence < 0.0 || minConfidence > 1.0) {
            throw InvalidArgumentException("minConfidence must be in [0.0, 1.0]")
        }
        val format = parseNumberFormat(request.optString("format", "auto"))
        val offsetX = request.optInt("offsetX", 0)
        val offsetY = request.optInt("offsetY", 0)
        val threshold = (minConfidence * 100.0).roundToInt().coerceIn(0, 100)

        var pendingModels: Pair<String, Map<String, String>>? = null
        withLockedScreenBitmap(
            frameId = frameId,
            timeoutMs = OCR_CAPABILITY_TIMEOUT_MS,
            prepareBeforeLock = { pendingModels = resolvePendingOcrModels(OCRAlphabet.LATIN) },
            prepareOnBitmap = { screenBitmap ->
                val area = parseDetectionArea(regionObj, screenBitmap.width, screenBitmap.height)
                pendingModels?.let { (detectPath, recPaths) ->
                    ensureOcrLoadedOnDetectorThread(detectPath, recPaths)
                }
                area
            },
        ) { screenBitmap, area, matchGeoGen, _ ->
            val screenWidth = screenBitmap.width
            val screenHeight = screenBitmap.height
            ensureSessionActiveInCoroutine()
            val result = imageDetector.detectNumber(
                detectionArea = area,
                threshold = threshold,
                numberFormatType = format,
            )
            val candidatesJson = buildOcrCandidatesJson(
                candidates = result.ocrCandidates,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                offsetX = offsetX,
                offsetY = offsetY,
                matchGeoGen = matchGeoGen,
            )
            val detectedValue = result.numberDetected
            if (!result.isDetected || detectedValue == null || !detectedValue.isFinite()) {
                JSONObject()
                    .put("found", false)
                    .put("text", result.recognizedText.orEmpty())
                    .put("candidates", candidatesJson)
            } else {
                buildAreaMatchJson(
                    result = result,
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    offsetX = offsetX,
                    offsetY = offsetY,
                    matchGeoGen = matchGeoGen,
                ).apply {
                    put("value", detectedValue)
                    put("text", result.recognizedText.orEmpty())
                    put("confidence", result.confidenceRate.coerceIn(0.0, 1.0))
                    put("candidates", candidatesJson)
                }
            }
        }
    }

    private suspend fun resolvePendingOcrModels(alphabet: OCRAlphabet): Pair<String, Map<String, String>>? {
        val repository = ocrModelsRepository ?: return null
        val alreadyLoaded = synchronized(ocrLock) { alphabet in loadedOcrAlphabets }
        if (alreadyLoaded) return null

        val detectionPath = repository.getDetectionModelPath()
        if (detectionPath.isNullOrEmpty()) {
            throw IllegalStateException("OCR detection model is unavailable")
        }
        val requestedPath = repository.getRecognitionModelPath(alphabet)
            ?: throw IllegalStateException("OCR model for '${alphabet.name}' is not installed")

        val targets = synchronized(ocrLock) { (loadedOcrAlphabets + alphabet + OCRAlphabet.LATIN).toSet() }
        val recognitionPaths = buildMap {
            put(alphabet.name, requestedPath)
            for (item in targets) {
                if (item != alphabet) {
                    repository.getRecognitionModelPath(item)?.let { put(item.name, it) }
                }
            }
        }
        return detectionPath to recognitionPaths
    }

    private fun ensureOcrLoadedOnDetectorThread(
        detectionPath: String,
        recognitionPaths: Map<String, String>,
    ) {
        val missing = synchronized(ocrLock) {
            recognitionPaths.keys.any { name ->
                OCRAlphabet.entries.firstOrNull { it.name == name }?.let { it !in loadedOcrAlphabets } ?: false
            }
        }
        if (!missing) return
        val ok = imageDetector.loadTextDetectionModels(detectionPath, recognitionPaths)
        if (!ok) {
            throw IllegalStateException("Failed to initialize native OCR models")
        }
        synchronized(ocrLock) {
            for (name in recognitionPaths.keys) {
                OCRAlphabet.entries.firstOrNull { it.name == name }?.let { loadedOcrAlphabets += it }
            }
        }
    }

    private inline fun <S, T> withLockedScreenBitmap(
        frameId: String?,
        timeoutMs: Long,
        noinline prepareBeforeLock: (suspend () -> Unit)? = null,
        crossinline prepareOnBitmap: (screenBitmap: Bitmap) -> S,
        crossinline block: (screenBitmap: Bitmap, prepared: S, matchGeoGen: Long, retained: Boolean) -> T,
    ): T = awaitCapability(timeoutMs) {
        prepareBeforeLock?.invoke()
        withContext(detectorDispatcher) {
            ensureSessionActiveInCoroutine()
            val retainedEntry = if (frameId != null) {
                acquireRetainedFrame(frameId)
                    ?: throw InvalidArgumentException("Frame $frameId is closed or unknown")
            } else {
                null
            }
            try {
                val matchGeoGen = retainedEntry?.geometryGen ?: geometryGeneration.get()
                val screenBitmap = retainedEntry?.bitmap ?: acquireLiveFrameOrThrow()
                ensureSessionActiveInCoroutine()
                val prepared = prepareOnBitmap(screenBitmap)
                ensureSessionActiveInCoroutine()
                imageDetector.setScreenBitmap(screenBitmap, METRICS_TAG)
                try {
                    val result = block(screenBitmap, prepared, matchGeoGen, retainedEntry != null)
                    if (retainedEntry == null && geometryGeneration.get() != matchGeoGen) {
                        throw IllegalStateException("Screen geometry changed during query; retry with current frame")
                    }
                    onActivityRecorded()
                    result
                } finally {
                    imageDetector.releaseScreenBitmap(screenBitmap)
                }
            } finally {
                if (retainedEntry != null) releaseRetainedFrameUse(retainedEntry)
            }
        }
    }

    private fun parseOcrAlphabet(raw: String): OCRAlphabet {
        val normalized = raw.trim().uppercase()
        return OCRAlphabet.entries.firstOrNull { it.name == normalized }
            ?: throw InvalidArgumentException("Unsupported OCR alphabet: '$raw'")
    }

    private fun parseNumberFormat(raw: String): NumberFormatType = when (raw.trim().lowercase()) {
        "auto" -> NumberFormatType.AUTO
        "dot", "dot_decimal" -> NumberFormatType.DOT_DECIMAL
        "comma", "comma_decimal" -> NumberFormatType.COMMA_DECIMAL
        else -> throw InvalidArgumentException("Unsupported number format: '$raw'")
    }

    private fun buildAreaMatchJson(
        result: DetectionResult,
        screenWidth: Int,
        screenHeight: Int,
        offsetX: Int,
        offsetY: Int,
        matchGeoGen: Long,
    ): JSONObject {
        val box = rectFromCenter(result.position, result.size, screenWidth, screenHeight)
        return JSONObject().apply {
            put("found", true)
            putRectAndTapPayload(this, box, screenWidth, screenHeight, offsetX, offsetY, matchGeoGen)
        }
    }

    private fun rectFromCenter(center: Point, size: Point, screenWidth: Int, screenHeight: Int): Rect {
        val width = size.x.coerceAtLeast(1)
        val height = size.y.coerceAtLeast(1)
        val left = (center.x - width / 2).coerceIn(0, (screenWidth - 1).coerceAtLeast(0))
        val top = (center.y - height / 2).coerceIn(0, (screenHeight - 1).coerceAtLeast(0))
        val right = (left + width).coerceAtMost(screenWidth)
        val bottom = (top + height).coerceAtMost(screenHeight)
        return Rect(left, top, right, bottom)
    }

    private fun putRectAndTapPayload(
        target: JSONObject,
        box: Rect,
        screenWidth: Int,
        screenHeight: Int,
        offsetX: Int,
        offsetY: Int,
        matchGeoGen: Long,
    ) {
        val left = box.left.coerceIn(0, (screenWidth - 1).coerceAtLeast(0))
        val top = box.top.coerceIn(0, (screenHeight - 1).coerceAtLeast(0))
        val right = box.right.coerceIn(left + 1, screenWidth.coerceAtLeast(left + 1))
        val bottom = box.bottom.coerceIn(top + 1, screenHeight.coerceAtLeast(top + 1))
        val clickX = (left + (right - left) / 2 + offsetX).coerceIn(0, (screenWidth - 1).coerceAtLeast(0))
        val clickY = (top + (bottom - top) / 2 + offsetY).coerceIn(0, (screenHeight - 1).coerceAtLeast(0))
        target.put("left", left)
        target.put("top", top)
        target.put("right", right)
        target.put("bottom", bottom)
        target.put("clickX", clickX)
        target.put("clickY", clickY)
        target.put("geometryGen", matchGeoGen)
    }

    private fun buildOcrCandidatesJson(
        candidates: List<OcrCandidateBox>,
        screenWidth: Int,
        screenHeight: Int,
        offsetX: Int,
        offsetY: Int,
        matchGeoGen: Long,
    ): JSONArray = JSONArray().apply {
        for (candidate in candidates) {
            if (candidate.bounds.width() <= 0 || candidate.bounds.height() <= 0) continue
            put(
                JSONObject().apply {
                    put("text", candidate.text)
                    put("confidence", candidate.recognitionConfidence.coerceIn(0.0, 1.0))
                    put("score", (candidate.matchScore / 100.0).coerceIn(0.0, 1.0))
                    putRectAndTapPayload(
                        target = this,
                        box = candidate.bounds,
                        screenWidth = screenWidth,
                        screenHeight = screenHeight,
                        offsetX = offsetX,
                        offsetY = offsetY,
                        matchGeoGen = matchGeoGen,
                    )
                },
            )
        }
    }

    private fun executeImageQueries(
        frameId: String?,
        stopOnFirst: Boolean,
        requests: List<ParsedImageRequest>,
    ): JSONArray = withLockedScreenBitmap(
        frameId = frameId,
        timeoutMs = CAPTURE_TIMEOUT_MS,
        prepareOnBitmap = { screenBitmap ->
            requests.map { parseDetectionArea(it.regionObj, screenBitmap.width, screenBitmap.height) }
        },
    ) { screenBitmap, areas, matchGeoGen, retained ->
        val screenWidth = screenBitmap.width
        val screenHeight = screenBitmap.height
        val results = JSONArray()
        for (index in requests.indices) {
            ensureSessionActiveInCoroutine()
            if (!retained && geometryGeneration.get() != matchGeoGen) {
                throw IllegalStateException("Screen geometry changed during query; retry with current frame")
            }
            val req = requests[index]
            val matchJson = detectSinglePrepared(
                request = req,
                area = areas[index],
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                matchGeoGen = matchGeoGen,
            )
            matchJson.put("index", index)
            results.put(matchJson)
            if (stopOnFirst && matchJson.optBoolean("found")) break
        }
        results
    }

    private fun detectSinglePrepared(
        request: ParsedImageRequest,
        area: Rect,
        screenWidth: Int,
        screenHeight: Int,
        matchGeoGen: Long,
    ): JSONObject {
        val scaledWidth = (request.templateBitmap.width * request.scale).roundToInt().coerceAtLeast(1)
        val scaledHeight = (request.templateBitmap.height * request.scale).roundToInt().coerceAtLeast(1)
        val threshold = ((1.0 - request.similarity) * 100.0).roundToInt().coerceIn(1, 99)

        val detectionResult = imageDetector.detectImage(
            conditionBitmap = request.templateBitmap,
            conditionWidth = scaledWidth,
            conditionHeight = scaledHeight,
            detectionArea = area,
            threshold = threshold,
        )

        if (!detectionResult.isDetected) {
            return JSONObject()
                .put("found", false)
                .put("template", request.templateName)
        }
        val width = detectionResult.size.x.coerceAtLeast(1)
        val height = detectionResult.size.y.coerceAtLeast(1)
        val left = (detectionResult.position.x - width / 2).coerceIn(0, (screenWidth - 1).coerceAtLeast(0))
        val top = (detectionResult.position.y - height / 2).coerceIn(0, (screenHeight - 1).coerceAtLeast(0))
        val right = (left + width).coerceAtMost(screenWidth)
        val bottom = (top + height).coerceAtMost(screenHeight)
        val clickX = (detectionResult.position.x + request.offsetX).coerceIn(0, (screenWidth - 1).coerceAtLeast(0))
        val clickY = (detectionResult.position.y + request.offsetY).coerceIn(0, (screenHeight - 1).coerceAtLeast(0))
        return JSONObject().apply {
            put("found", true)
            put("template", request.templateName)
            put("score", detectionResult.confidenceRate)
            put("left", left)
            put("top", top)
            put("right", right)
            put("bottom", bottom)
            put("clickX", clickX)
            put("clickY", clickY)
            put("geometryGen", matchGeoGen)
        }
    }

    @Keep
    override fun readPixelJson(requestJson: String): String = envelope {
        val request = JSONObject(requestJson)
        val x = request.getInt("x")
        val y = request.getInt("y")
        val frameId = request.optString("frameId").takeIf { !request.isNull("frameId") && it.isNotEmpty() }

        awaitCapability(CAPTURE_TIMEOUT_MS) {
            withContext(detectorDispatcher) {
                ensureSessionActiveInCoroutine()
                val retainedEntry = if (frameId != null) {
                    acquireRetainedFrame(frameId)
                        ?: throw InvalidArgumentException("Frame $frameId is closed or unknown")
                } else {
                    null
                }
                try {
                    val bitmap = retainedEntry?.bitmap ?: acquireLiveFrameOrThrow()
                    if (x < 0 || x >= bitmap.width || y < 0 || y >= bitmap.height) {
                        throw InvalidArgumentException("Pixel ($x, $y) is outside frame ${bitmap.width}x${bitmap.height}")
                    }
                    val pixel = bitmap.getPixel(x, y)
                    JSONObject().apply {
                        put("r", (pixel ushr 16) and 0xFF)
                        put("g", (pixel ushr 8) and 0xFF)
                        put("b", pixel and 0xFF)
                    }
                } finally {
                    if (retainedEntry != null) releaseRetainedFrameUse(retainedEntry)
                }
            }
        }
    }

    @Keep
    override fun tapJson(requestJson: String): String = envelope {
        val request = JSONObject(requestJson)
        val x = request.getInt("x")
        val y = request.getInt("y")
        val durationMs = request.optLong("durationMs", DEFAULT_TAP_DURATION_MS).coerceIn(1L, MAX_TOUCH_DURATION_MS)
        val expectedGeoGen = if (request.has("geometryGen") && !request.isNull("geometryGen")) {
            request.getLong("geometryGen")
        } else {
            null
        }
        if (expectedGeoGen != null && expectedGeoGen != geometryGeneration.get()) {
            throw IllegalStateException("Screen geometry changed after match; recapture before tapping")
        }
        validateScreenPoint(x, y)

        val gesture = buildClickGesture(Point(x, y), durationMs = durationMs, random = null)
        val completed = awaitCapability(gestureTimeoutMs(durationMs)) {
            actionExecutor.dispatchGesture(gesture) {
                canDispatchTouch() && (expectedGeoGen == null || expectedGeoGen == geometryGeneration.get())
            }
        }
        onActivityRecorded()
        JSONObject().put("completed", completed)
    }

    @Keep
    override fun swipeJson(requestJson: String): String = envelope {
        val request = JSONObject(requestJson)
        val startX = request.getInt("startX")
        val startY = request.getInt("startY")
        val endX = request.getInt("endX")
        val endY = request.getInt("endY")
        val durationMs = request.optLong("durationMs", DEFAULT_SWIPE_DURATION_MS).coerceIn(1L, MAX_TOUCH_DURATION_MS)
        validateScreenPoint(startX, startY)
        validateScreenPoint(endX, endY)

        val gesture = buildSwipeGesture(
            from = Point(startX, startY),
            to = Point(endX, endY),
            swipePath = null,
            durationMs = durationMs,
            random = null,
        )
        val completed = awaitCapability(gestureTimeoutMs(durationMs)) {
            actionExecutor.dispatchGesture(gesture, ::canDispatchTouch)
        }
        onActivityRecorded()
        JSONObject().put("completed", completed)
    }

    @Keep
    override fun multiSwipeJson(requestJson: String): String = envelope {
        val request = JSONObject(requestJson)
        val pathsArray = request.getJSONArray("paths")
        if (pathsArray.length() !in 1..10) {
            throw InvalidArgumentException("Multi-swipe requires 1 to 10 finger paths")
        }
        val builder = CombinedGestureBuilder(random = null)
        var maxDurationMs = 1L
        for (i in 0 until pathsArray.length()) {
            val waypoints = pathsArray.getJSONArray(i)
            if (waypoints.length() < 2) {
                throw InvalidArgumentException("Each finger path requires at least 2 waypoints")
            }
            val path = Path()
            var totalDurationMs = 0L
            var prevX = 0f
            var prevY = 0f
            for (j in 0 until waypoints.length()) {
                val wp = waypoints.getJSONObject(j)
                val x = wp.getDouble("x").roundToInt()
                val y = wp.getDouble("y").roundToInt()
                validateScreenPoint(x, y)
                val holdMs = wp.optLong("holdMs", 0L).coerceIn(0L, MAX_TOUCH_DURATION_MS)
                val speedPxPerMs = wp.optDouble("speed", 20.0).coerceAtLeast(0.01)
                if (j == 0) {
                    path.safeMoveTo(x, y)
                } else {
                    val dist = hypot((x - prevX).toDouble(), (y - prevY).toDouble())
                    totalDurationMs += (dist / speedPxPerMs).roundToInt().coerceAtLeast(1)
                    path.safeLineTo(x, y)
                }
                totalDurationMs += holdMs
                prevX = x.toFloat()
                prevY = y.toFloat()
            }
            val clampedDuration = totalDurationMs.coerceIn(1L, MAX_TOUCH_DURATION_MS)
            maxDurationMs = maxOf(maxDurationMs, clampedDuration)
            builder.addStroke(path, clampedDuration, waitBeforeMs = 0L, waitAfterMs = 0L)
        }
        val combined = builder.build()
        val completed = awaitCapability(gestureTimeoutMs(maxDurationMs)) {
            val ok = actionExecutor.dispatchGesture(combined.description, ::canDispatchTouch)
            if (ok && combined.tailDelayMs > 0L) delay(combined.tailDelayMs)
            ok
        }
        onActivityRecorded()
        JSONObject().put("completed", completed)
    }

    @Keep
    override fun globalActionJson(action: String): String = envelope {
        val actionId = when (action) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> throw InvalidArgumentException("Unsupported global action: $action")
        }
        val completed = awaitCapability(GLOBAL_ACTION_TIMEOUT_MS) {
            withContext(Dispatchers.Main.immediate) {
                ensureSessionActiveInCoroutine()
                actionExecutor.performGlobalAction(actionId)
            }
        }
        onActivityRecorded()
        JSONObject().put("completed", completed)
    }

    /**
     * Writes text into the currently focused accessibility input without logging the entered text.
     */
    @Keep
    override fun setTextJson(requestJson: String): String = envelope {
        val req = try {
            JSONObject(requestJson)
        } catch (_: JSONException) {
            throw InvalidArgumentException("Invalid set_text request JSON")
        }
        val text = req.opt("text") as? String
            ?: throw InvalidArgumentException("set_text requires a string 'text' field")
        if (text.length > MAX_SET_TEXT_LENGTH) {
            throw InvalidArgumentException("set_text text length exceeds $MAX_SET_TEXT_LENGTH characters")
        }
        val rawSubmit = req.opt("submit")
        val validateInput = when {
            rawSubmit == null || rawSubmit === JSONObject.NULL -> false
            rawSubmit is Boolean -> rawSubmit
            else -> throw InvalidArgumentException("set_text 'submit' must be a boolean")
        }
        val completed = awaitCapability(SET_TEXT_TIMEOUT_MS) {
            withContext(Dispatchers.Main.immediate) {
                // Re-check stop state immediately before the Accessibility side effect on Main.
                ensureSessionActiveInCoroutine()
                actionExecutor.writeTextOnFocusedItem(text, validateInput)
            }
        }
        onActivityRecorded()
        JSONObject().put("completed", completed)
    }

    /**
     * Saves a retained or freshly captured frame into the script's app-private diagnostic folder
     * without logging image contents or requiring external storage permissions.
     */
    @Keep
    override fun saveFrameJson(requestJson: String): String = envelope {
        val req = try {
            JSONObject(requestJson)
        } catch (_: JSONException) {
            throw InvalidArgumentException("Invalid save_frame request JSON")
        }
        val frameId = when (val rawFrameId = req.opt("frameId")) {
            null, JSONObject.NULL -> null
            is String -> rawFrameId.takeIf { it.isNotEmpty() }
                ?: throw InvalidArgumentException("save_frame 'frameId' must not be empty")
            else -> throw InvalidArgumentException("save_frame 'frameId' must be a string")
        }
        val location = when (val rawLocation = req.opt("location")) {
            null, JSONObject.NULL -> "log"
            "log", "data" -> rawLocation as String
            else -> throw InvalidArgumentException("save_frame 'location' must be 'log' or 'data'")
        }
        val format = when (val rawFormat = req.opt("format")) {
            null, JSONObject.NULL -> "png"
            "png", "jpeg" -> rawFormat as String
            else -> throw InvalidArgumentException("save_frame 'format' must be 'png' or 'jpeg'")
        }
        val rawQuality = req.opt("quality")
        val quality = when {
            rawQuality == null || rawQuality === JSONObject.NULL -> DEFAULT_SAVE_QUALITY
            rawQuality is Int && rawQuality in 1..100 -> rawQuality
            else -> throw InvalidArgumentException("save_frame 'quality' must be an integer between 1 and 100")
        }
        val relPathInput = when (val rawPath = req.opt("path")) {
            null, JSONObject.NULL -> null
            is String -> {
                val validated = try {
                    AdvancedProjectPaths.validateRelativePath(rawPath)
                } catch (error: IllegalArgumentException) {
                    throw InvalidArgumentException(error.message ?: "Invalid diagnostic frame path")
                }
                if (validated.length > MAX_SAVED_FRAME_PATH_LENGTH) {
                    throw InvalidArgumentException("Diagnostic frame path exceeds $MAX_SAVED_FRAME_PATH_LENGTH characters")
                }
                if (validated.split('/').any { it.startsWith(".tmp-") }) {
                    throw InvalidArgumentException("Diagnostic frame path cannot use reserved '.tmp-' prefix")
                }
                validated
            }
            else -> throw InvalidArgumentException("save_frame 'path' must be a relative string")
        }

        val locationRoot = when (location) {
            "log" -> logDir
            "data" -> dataDir
            else -> null
        } ?: throw IllegalStateException("Script ${location}_dir is unavailable")

        val ext = if (format == "jpeg") "jpg" else "png"
        val compressFormat = if (format == "jpeg") Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG
        val relativePath = relPathInput ?: "frame-${savedFrameCounter.incrementAndGet()}.$ext"

        val result = awaitCapability(SAVE_FRAME_TIMEOUT_MS) {
            var retainedEntry: RetainedFrame? = null
            var liveBitmap: Bitmap? = null
            onCleanupStarted()
            try {
                val bitmap = if (frameId != null) {
                    retainedEntry = acquireRetainedFrame(frameId)
                        ?: throw InvalidArgumentException("Frame $frameId is invalid or already closed")
                    retainedEntry.bitmap
                } else {
                    withContext(detectorDispatcher) {
                        // Claim the copy before cancellation can discard the dispatcher result.
                        acquireBitmapOrThrow(screenSource::takeScreenshot).also { liveBitmap = it }
                    }
                }

                withContext(ioDispatcher) {
                    ensureSessionActiveInCoroutine()
                    writeDiagnosticFrameFile(
                        locationRoot = locationRoot,
                        relativePath = relativePath,
                        bitmap = bitmap,
                        compressFormat = compressFormat,
                        quality = quality,
                    )
                }
            } finally {
                retainedEntry?.let { releaseRetainedFrameUse(it) }
                liveBitmap?.let { if (!it.isRecycled) it.recycle() }
                onCleanupFinished()
            }
        }
        onActivityRecorded()
        result
    }

    /**
     * Launches an ordinary app's exported launcher activity by package name via AndroidActionExecutor.
     */
    @Keep
    override fun launchAppJson(packageName: String): String = envelope {
        val clean = packageName.trim()
        if (clean.length > MAX_PACKAGE_NAME_LENGTH || !PACKAGE_NAME_REGEX.matches(clean)) {
            throw InvalidArgumentException("Invalid package name")
        }
        val pm = packageManager
            ?: return@envelope JSONObject().put("completed", false)
        val launchIntent = resolveLauncherIntent(pm, clean)
            ?: return@envelope JSONObject().put("completed", false)

        val completed = awaitCapability(GLOBAL_ACTION_TIMEOUT_MS) {
            withContext(Dispatchers.Main.immediate) {
                ensureSessionActiveInCoroutine()
                actionExecutor.startActivity(launchIntent)
                true
            }
        }
        onActivityRecorded()
        JSONObject().put("completed", completed)
    }

    @Keep
    override fun notifyRoutineStarted() {
        onRoutineStarted()
    }

    @Keep
    override fun notifyRoutineFinished() {
        onRoutineFinished()
    }

    internal fun releaseAllResources() {
        val toRecycle = synchronized(frameLock) {
            val entries = retainedFrames.values.toList()
            retainedFrames.clear()
            entries.mapNotNull { entry ->
                entry.pendingRecycle = true
                if (entry.useCount == 0 && !entry.bitmap.isRecycled) entry.bitmap else null
            }
        }
        toRecycle.forEach { it.recycle() }
        synchronized(templateCacheLock) {
            templateCache.clear()
        }
    }

    private suspend fun acquireLiveFrameOrThrow(): Bitmap =
        acquireBitmapOrThrow(screenSource::acquireLatestBitmap)

    private suspend fun acquireBitmapOrThrow(acquire: suspend () -> Bitmap?): Bitmap {
        var attempts = 0
        while (attempts < LIVE_FRAME_RETRY_COUNT) {
            ensureSessionActiveInCoroutine()
            if (screenSource.isCaptureGeometryReady()) {
                acquire()?.let { bitmap ->
                    recordCaptureTimestamp()
                    return bitmap
                }
            }
            attempts++
            delay(LIVE_FRAME_RETRY_DELAY_MS)
        }
        throw IllegalStateException("Screen capture frame is unavailable")
    }

    private fun recordCaptureTimestamp() {
        captureCount.incrementAndGet()
        if (firstFrameTimestampMs == null) {
            firstFrameTimestampMs = System.currentTimeMillis()
        }
    }

    private fun ensureSessionActiveInCoroutine() {
        if (!isSessionUsable()) {
            throw RunStoppedException(stopReasonProvider() ?: AdvancedStopReason.USER_STOP)
        }
    }

    private fun loadTemplateBitmap(name: String): Bitmap? {
        synchronized(templateCacheLock) {
            templateCache[name]?.let { cached ->
                if (!cached.isRecycled) return cached
                templateCache.remove(name)
            }
        }
        val loaded = templateProvider.loadTemplate(name) ?: return null
        synchronized(templateCacheLock) {
            if (templateCache.size >= MAX_CACHED_TEMPLATES) {
                val oldestKey = templateCache.keys.firstOrNull()
                if (oldestKey != null) templateCache.remove(oldestKey)
            }
            templateCache[name] = loaded
        }
        return loaded
    }

    private fun parseDetectionArea(regionObj: JSONObject?, screenWidth: Int, screenHeight: Int): Rect {
        if (regionObj == null) return Rect(0, 0, screenWidth, screenHeight)
        val left = regionObj.getInt("left")
        val top = regionObj.getInt("top")
        val right = regionObj.getInt("right")
        val bottom = regionObj.getInt("bottom")
        if (left < 0 || top < 0 || right > screenWidth || bottom > screenHeight || right <= left || bottom <= top) {
            throw InvalidArgumentException(
                "Detection region [$left,$top,$right,$bottom] is outside screen ${screenWidth}x$screenHeight",
            )
        }
        return Rect(left, top, right, bottom)
    }

    private fun validateScreenPoint(x: Int, y: Int) {
        val size = screenSource.displayConfig.sizePx
        if (size.x > 0 && size.y > 0 && (x < 0 || y < 0 || x >= size.x || y >= size.y)) {
            throw InvalidArgumentException("Point ($x, $y) is outside display ${size.x}x${size.y}")
        }
    }

    private fun writeDiagnosticFrameFile(
        locationRoot: File,
        relativePath: String,
        bitmap: Bitmap,
        compressFormat: Bitmap.CompressFormat,
        quality: Int,
    ): JSONObject {
        val framesRoot = prepareFramesRoot(locationRoot)
        val targetFile = resolveContainedTargetFile(framesRoot, relativePath)

        var tmpFile: File? = null
        var committed = false
        try {
            tmpFile = File(framesRoot, ".tmp-${UUID.randomUUID()}.part")
            val writtenBytes = writeBoundedBitmap(tmpFile, bitmap, compressFormat, quality)
            ensureSessionActiveInCoroutine()
            synchronized(saveLock) {
                ensureSessionActiveInCoroutine()
                val recheckedTarget = resolveContainedTargetFile(framesRoot, relativePath)
                recheckedTarget.parentFile?.let { parent ->
                    if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                        throw IOException("Failed to create diagnostic frame subdirectory")
                    }
                    ensureNoSymlinkChain(framesRoot, parent)
                }
                if (recheckedTarget.isDirectory) {
                    throw InvalidArgumentException("Target diagnostic frame path points to a directory")
                }
                purgeStaleTempFiles(framesRoot, keep = tmpFile)
                moveReplacing(tmpFile, recheckedTarget)
                committed = true
                enforceSavedFrameRetention(framesRoot, keep = recheckedTarget)
                return JSONObject().apply {
                    put("path", recheckedTarget.absolutePath)
                    put("relativePath", "$DIAGNOSTIC_FRAMES_DIR/$relativePath")
                    put("bytes", writtenBytes)
                    put("width", bitmap.width)
                    put("height", bitmap.height)
                }
            }
        } finally {
            if (!committed) {
                tmpFile?.delete()
            }
        }
    }

    private fun prepareFramesRoot(locationRoot: File): File {
        if (AdvancedProjectPaths.isSymbolicLink(locationRoot)) {
            throw IOException("Diagnostic root directory must not be a symlink")
        }
        if (!locationRoot.exists() && !locationRoot.mkdirs() && !locationRoot.isDirectory) {
            throw IOException("Could not create script diagnostic directory")
        }
        val framesRoot = File(locationRoot, DIAGNOSTIC_FRAMES_DIR)
        if (AdvancedProjectPaths.isSymbolicLink(framesRoot)) {
            throw IOException("Diagnostic frames directory must not be a symlink")
        }
        if (!framesRoot.exists() && !framesRoot.mkdirs() && !framesRoot.isDirectory) {
            throw IOException("Could not create diagnostic frames directory")
        }
        val canonical = framesRoot.canonicalFile
        if (!canonical.isDirectory) {
            throw IOException("Diagnostic frames root is not a directory")
        }
        return canonical
    }

    private fun resolveContainedTargetFile(canonicalFramesRoot: File, relativePath: String): File {
        val candidate = File(canonicalFramesRoot, relativePath)
        ensureNoSymlinkChain(canonicalFramesRoot, candidate)
        val canonicalTarget = candidate.canonicalFile
        val rootPath = canonicalFramesRoot.path
        val rootPrefix = if (rootPath.endsWith(File.separator)) rootPath else rootPath + File.separator
        if (canonicalTarget == canonicalFramesRoot || !canonicalTarget.path.startsWith(rootPrefix)) {
            throw InvalidArgumentException("Diagnostic frame path escapes host frames directory")
        }
        if (canonicalTarget.isDirectory) {
            throw InvalidArgumentException("Target diagnostic frame path points to a directory")
        }
        return canonicalTarget
    }

    private fun ensureNoSymlinkChain(canonicalRoot: File, descendent: File) {
        var current: File? = descendent
        while (current != null && current != canonicalRoot) {
            if (AdvancedProjectPaths.isSymbolicLink(current)) {
                throw InvalidArgumentException("Symlinks are not permitted inside diagnostic frames storage")
            }
            current = current.parentFile
        }
    }

    private fun writeBoundedBitmap(
        tmpFile: File,
        bitmap: Bitmap,
        compressFormat: Bitmap.CompressFormat,
        quality: Int,
    ): Long {
        var bytesWritten = 0L
        BufferedOutputStream(FileOutputStream(tmpFile)).use { buffered ->
            val bounded = object : FilterOutputStream(buffered) {
                override fun write(b: Int) {
                    checkWriteBudget(bytesWritten + 1L)
                    out.write(b)
                    bytesWritten++
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    checkWriteBudget(bytesWritten + len.toLong())
                    out.write(b, off, len)
                    bytesWritten += len.toLong()
                }

                private fun checkWriteBudget(nextTotal: Long) {
                    ensureSessionActiveInCoroutine()
                    if (nextTotal > MAX_SAVED_FRAME_BYTES) {
                        throw IOException("Saved frame exceeds ${MAX_SAVED_FRAME_BYTES} byte limit")
                    }
                }
            }
            if (!bitmap.compress(compressFormat, quality, bounded)) {
                throw IOException("Could not encode diagnostic frame")
            }
            bounded.flush()
        }
        return bytesWritten
    }

    private fun purgeStaleTempFiles(canonicalFramesRoot: File, keep: File) {
        canonicalFramesRoot.listFiles()?.forEach { entry ->
            if (entry != keep && entry.isFile && entry.name.startsWith(".tmp-")) {
                entry.delete()
            }
        }
    }

    private fun moveReplacing(source: File, target: File) {
        AdvancedProjectPaths.moveReplacing(
            source = source,
            target = target,
            replaceErrorMessage = "Could not replace existing diagnostic frame",
            renameErrorMessage = "Could not move diagnostic frame into place",
        )
    }

    private fun enforceSavedFrameRetention(canonicalFramesRoot: File, keep: File) {
        val allFiles = canonicalFramesRoot.walkTopDown()
            .filter { it.isFile && !it.name.startsWith(".tmp-") }
            .toMutableList()
        var totalBytes = allFiles.sumOf { it.length() }
        if (allFiles.size <= MAX_SAVED_FRAMES_COUNT && totalBytes <= MAX_SAVED_FRAMES_TOTAL_BYTES) {
            return
        }
        val candidates = allFiles
            .filter { it != keep }
            .sortedWith(compareBy<File>({ it.lastModified() }, { it.name }))
        var remainingCount = allFiles.size
        for (oldFile in candidates) {
            if (remainingCount <= MAX_SAVED_FRAMES_COUNT && totalBytes <= MAX_SAVED_FRAMES_TOTAL_BYTES) {
                break
            }
            val size = oldFile.length()
            if (oldFile.delete()) {
                remainingCount--
                totalBytes = (totalBytes - size).coerceAtLeast(0L)
                pruneEmptyAncestors(oldFile.parentFile, canonicalFramesRoot)
            }
        }
    }

    private fun pruneEmptyAncestors(startDir: File?, stopAt: File) {
        var dir = startDir
        while (dir != null && dir != stopAt) {
            val contents = dir.listFiles()
            if (contents == null || contents.isNotEmpty()) break
            if (!dir.delete()) break
            dir = dir.parentFile
        }
    }

    private fun resolveLauncherIntent(pm: PackageManager, packageName: String): Intent? {
        val query = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setPackage(packageName)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.resolveActivity(query, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(query, 0)
        }
        val info = resolved?.activityInfo ?: return null
        if (!info.exported || info.packageName != packageName) return null
        return Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = ComponentName(info.packageName, info.name)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        }
    }

    private fun gestureTimeoutMs(durationMs: Long): Long =
        maxOf(durationMs * 2L + 1_500L, MIN_GESTURE_BRIDGE_TIMEOUT_MS)

    private companion object {
        const val MAX_RETAINED_FRAMES = 4
        const val MAX_CACHED_TEMPLATES = 32
        const val MAX_BATCH_QUERIES = 32
        const val CAPTURE_TIMEOUT_MS = 5_000L
        const val SAVE_FRAME_TIMEOUT_MS = 5_000L
        const val MAX_SAVED_FRAME_BYTES = 8L * 1024L * 1024L
        const val MAX_SAVED_FRAMES_COUNT = 20
        const val MAX_SAVED_FRAMES_TOTAL_BYTES = 20L * 1024L * 1024L
        const val MAX_SAVED_FRAME_PATH_LENGTH = 180
        const val DEFAULT_SAVE_QUALITY = 85
        const val DIAGNOSTIC_FRAMES_DIR = "frames"
        const val OCR_CAPABILITY_TIMEOUT_MS = 10_000L
        const val MAX_OCR_QUERY_LENGTH = 256
        const val GLOBAL_ACTION_TIMEOUT_MS = 2_000L
        const val SET_TEXT_TIMEOUT_MS = GLOBAL_ACTION_TIMEOUT_MS
        const val MAX_SET_TEXT_LENGTH = 10_000
        const val MAX_PACKAGE_NAME_LENGTH = 255
        val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
        const val MIN_GESTURE_BRIDGE_TIMEOUT_MS = 5_000L
        const val DEFAULT_TAP_DURATION_MS = 50L
        const val DEFAULT_SWIPE_DURATION_MS = 300L
        const val LIVE_FRAME_RETRY_COUNT = 25
        const val LIVE_FRAME_RETRY_DELAY_MS = 20L
        const val METRICS_TAG = "AdvancedPython"
    }
}

private fun DisplayConfig.toRotationDegrees(): Int = when (rotation) {
    Surface.ROTATION_90 -> 90
    Surface.ROTATION_180 -> 180
    Surface.ROTATION_270 -> 270
    else -> 0
}
