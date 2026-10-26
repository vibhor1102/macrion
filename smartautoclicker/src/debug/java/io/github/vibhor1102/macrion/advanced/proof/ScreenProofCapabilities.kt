/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedTextTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedSettingValue
import io.github.vibhor1102.macrion.advanced.storage.AdvancedNumberTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedReferenceLayout
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedReferenceLayout
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedNumberTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedTextTarget
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRAlphabet
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.common.actions.gesture.dispatchTimedSwipe
import io.github.vibhor1102.macrion.core.common.actions.gesture.TimedSwipePlan
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.ImageMatchMask
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.NativeDetector
import io.github.vibhor1102.macrion.core.display.recorder.DisplayRecorder
import io.github.vibhor1102.macrion.core.display.config.DisplayInfo
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray

/** Screen operations share one capture lane and one gesture lane for the loaded macro. */
internal class ScreenProofCapabilities(
    private val recorder: DisplayRecorder,
    private val actions: AndroidActionExecutor,
    private val nativeDispatcher: CoroutineDispatcher,
    readyBitmap: Bitmap?,
    doneBitmap: Bitmap?,
    targetArea: Rect,
    displaySize: Point,
    ownedImageTargets: List<AdvancedImageTarget>? = null,
    private val settingReader: (suspend (String) -> AdvancedSettingValue)? = null,
    private val detectorFactory: () -> ImageDetector? = NativeDetector::newInstance,
    private val allowDisplayGestures: Boolean = false,
    ownedColorTargets: List<AdvancedColorTarget> = emptyList(),
    ownedTextTargets: List<AdvancedTextTarget> = emptyList(),
    ownedNumberTargets: List<AdvancedNumberTarget> = emptyList(),
    ownedGestures: List<io.github.vibhor1102.macrion.advanced.storage.AdvancedGestureResource> = emptyList(),
    private val ocrModelsProvider: (suspend (Set<OCRAlphabet>) -> ScreenProofOcrModels)? = null,
    private val referenceLayout: AdvancedReferenceLayout? = null,
    private val displayInfoProvider: (suspend () -> DisplayInfo)? = null,
    private val ensureSessionUsable: () -> Unit,
) : PythonWorkerCapabilityExecutor {
    private val area = Rect(targetArea)
    private val dimensions = Point(displaySize)
    private val gestureArea = if (allowDisplayGestures) Rect(0, 0, dimensions.x, dimensions.y) else Rect(area)
    private val targets = mutableMapOf<String, Bitmap>()
    private val encodedTargets = ownedImageTargets?.associate { it.id to it.encodedImage.copyOf() }
    private val targetThresholds = ownedImageTargets?.associate { it.id to it.threshold }
        ?: mapOf("ready" to AdvancedImageTarget.DEFAULT_THRESHOLD, "done" to AdvancedImageTarget.DEFAULT_THRESHOLD)
    private val targetGeometry = ownedImageTargets?.associate { it.id to it.geometry } ?: emptyMap()
    private val colorTargets = ownedColorTargets.map { it.copy(area = it.area.copy()) }.associateBy { it.id }
    private val textTargets = ownedTextTargets.map { it.copy(area = it.area?.copy()) }.associateBy { it.id }
    private val numberTargets = ownedNumberTargets.map { it.copy(area = it.area.copy()) }.associateBy { it.id }
    private val gestures = ownedGestures.associateBy { it.id }
    private val deviceActions = AdvancedDeviceActions(actions)
    private val nativeMutex = Mutex()
    private val retainedFrames = RetainedScreenFrames()
    private val capturedImages = RunImageTemplates()
    private val gestureMutex = Mutex()
    private var gestureReleaseFailed = false
    private var detector: ImageDetector? = null
    private var closed = false
    private var initialized = false
    private var loadedOcrAlphabets = emptySet<OCRAlphabet>()

    init {
        referenceLayout?.let(::validateAdvancedReferenceLayout)
        val imageIds = ownedImageTargets?.map { it.id } ?: listOf("ready", "done")
        val allIds = imageIds + ownedColorTargets.map { it.id } + ownedTextTargets.map { it.id } + ownedNumberTargets.map { it.id }
        require(allIds.distinct().size == allIds.size) { "The macro has duplicate screen target IDs." }
        require(!allowDisplayGestures || ownedImageTargets != null && ownedImageTargets.all { it.geometry != null }) {
            "Screen macros need captured image targets with recorded display geometry."
        }
        if (ownedImageTargets == null) {
            try {
                targets["ready"] = checkNotNull(checkNotNull(readyBitmap).copy(Bitmap.Config.ARGB_8888, false))
                targets["done"] = checkNotNull(checkNotNull(doneBitmap).copy(Bitmap.Config.ARGB_8888, false))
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
            detectionCheckpoint()
            if (initialized) return@withLock
            check(dimensions.x > 0 && dimensions.y > 0 && !area.isEmpty &&
                Rect(0, 0, dimensions.x, dimensions.y).contains(area)
            ) { "The diagnostic target is outside the captured display." }
            ensureSessionUsable()
            decodeOwnedTargets()
            colorTargets.values.forEach { ensureSessionUsable(); validateAdvancedColorTarget(it) }
            textTargets.values.forEach { ensureSessionUsable(); validateAdvancedTextTarget(it) }
            numberTargets.values.forEach { ensureSessionUsable(); validateAdvancedNumberTarget(it) }
            gestures.values.forEach { ensureSessionUsable(); io.github.vibhor1102.macrion.advanced.storage.validateAdvancedGesture(it) }
            val initialAlphabets = textTargets.values.map { it.alphabet }.toSet() +
                if (numberTargets.isEmpty()) emptySet() else setOf(OCRAlphabet.LATIN)
            val ocrModels = if (textTargets.isEmpty() && numberTargets.isEmpty()) null else {
                val provider = checkNotNull(ocrModelsProvider) { "Text detection model preparation is unavailable." }
                val alphabets = textTargets.values.map { it.alphabet }.toSet() +
                    if (numberTargets.isEmpty()) emptySet() else setOf(OCRAlphabet.LATIN)
                val prepared = provider(alphabets)
                detectionCheckpoint()
                check(prepared.detectionPath.isNotBlank()) { "The text detection model is unavailable." }
                val recognition = alphabets.associate { alphabet ->
                    val path = prepared.recognitionPaths[alphabet.name]
                    check(!path.isNullOrBlank()) { "The ${alphabet.name} text recognition model is unavailable." }
                    alphabet.name to path
                }
                ScreenProofOcrModels(prepared.detectionPath, recognition)
            }
            detectionCheckpoint()
            detector = checkNotNull(detectorFactory()) { "The image detection engine is unavailable." }
            val activeDetector = checkNotNull(detector)
            activeDetector.init()
            detectionCheckpoint()
            if (ocrModels != null) {
                check(activeDetector.loadTextDetectionModels(ocrModels.detectionPath, ocrModels.recognitionPaths)) {
                    "The text detection models could not be loaded."
                }
                detectionCheckpoint()
                loadedOcrAlphabets = initialAlphabets
            }
            initialized = true
        }
    }

    override suspend fun execute(operation: String, payload: String): String {
        val arguments = JSONObject(payload)
        return when (operation) {
            "screen_info" -> withContext(nativeDispatcher) {
                nativeMutex.withLock {
                    require(arguments.length() == 0) { "Screen metadata takes no arguments." }
                    detectionCheckpoint()
                    check(initialized) { "The screen session is not ready." }
                    JSONObject().put("width", dimensions.x).put("height", dimensions.y).toString()
                }
            }
            "find_images" -> findImages(arguments)
            "find_image_set" -> findImageSet(arguments)
            "template_size" -> templateSize(arguments)
            "capture_template" -> captureTemplate(arguments)
            "clear_template" -> clearTemplate(arguments)
            "template_catalog" -> withContext(nativeDispatcher) {
                nativeMutex.withLock {
                    require(arguments.length() == 0) { "The captured-image catalog takes no arguments." }
                    detectionCheckpoint()
                    check(initialized) { "The screen session is not ready." }
                    captureCatalog(JSONObject()).toString()
                }
            }
            "screen_details" -> screenDetails(arguments)
            "read_text" -> readText(arguments)
            "screen_pixels" -> screenPixels(arguments)
            "capture_frame", "release_frame", "frame_pixels" -> frameOperation(operation, arguments)
            "detect_image" -> detect(arguments.getString("target"), arguments)
            "detect_images" -> detectImages(arguments)
            "detect_color" -> detectColor(arguments)
            "detect_text" -> detectText(arguments)
            "detect_number" -> detectNumber(arguments)
            "detect_screen" -> detectScreen(arguments)
            "gesture" -> dispatchRecordedGesture(resolveAdvancedRecordedGesture(
                resolveAdvancedGesturePayload(arguments, dimensions, gestures, referenceLayout), gestureArea))
            "tap", "swipe" -> gesture(resolveScreenProofGestureOptions(operation, arguments, gestureArea))
            "timed_swipe" -> timedSwipe(resolveAdvancedTimedSwipe(arguments, dimensions, gestureArea))
            "read_setting" -> readSetting(arguments.getString("key"))
            in AdvancedDeviceActions.operations -> deviceActions.execute(operation, arguments) {
                ensureSessionUsable()
                check(!closed) { "The macro session has ended." }
            }
            else -> throw IllegalArgumentException("Unsupported diagnostic operation: $operation")
        }
    }

    private suspend fun screenDetails(arguments: JSONObject): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            require(arguments.length() == 0) { "Screen details take no arguments." }
            detectionCheckpoint()
            check(initialized) { "The screen session is not ready." }
            val info = displayInfoProvider?.invoke()
            detectionCheckpoint()
            check(info == null || info.widthPx == dimensions.x && info.heightPx == dimensions.y) {
                "The reported display geometry differs from this capture session."
            }
            val cutout = info?.cutoutInsets?.let {
                JSONObject().put("left", it.left).put("top", it.top).put("right", it.right).put("bottom", it.bottom)
            } ?: JSONObject.NULL
            JSONObject().put("width", dimensions.x).put("height", dimensions.y)
                .put("rotation", info?.rotationDegrees ?: JSONObject.NULL)
                .put("densityDpi", info?.densityDpi ?: JSONObject.NULL)
                .put("cutoutInsets", cutout).toString()
        }
    }

    /** Raw reads may be the first use of OCR in a macro with no saved text conditions. */
    private suspend fun ensureOcrAlphabet(alphabet: OCRAlphabet) {
        if (alphabet in loadedOcrAlphabets) return
        val requested = loadedOcrAlphabets + alphabet
        val prepared = checkNotNull(ocrModelsProvider) { "Text reading model preparation is unavailable." }(requested)
        detectionCheckpoint()
        check(prepared.detectionPath.isNotBlank() && requested.all { !prepared.recognitionPaths[it.name].isNullOrBlank() }) {
            "The requested OCR models are unavailable."
        }
        check(checkNotNull(detector).loadTextDetectionModels(prepared.detectionPath,
            requested.associate { it.name to prepared.recognitionPaths.getValue(it.name) })) {
            "The text reading models could not be loaded."
        }
        detectionCheckpoint()
        loadedOcrAlphabets = requested
    }

    private suspend fun readText(arguments: JSONObject): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            detectionCheckpoint()
            require(arguments.keys().asSequence().all { it in setOf("target", "region", "layout", "frame", "alphabet", "minConfidence", "scale") }) {
                "Unsupported text reading option"
            }
            val target = if (arguments.has("target")) arguments.get("target") as? String
                ?: throw IllegalArgumentException("A text reading target must be a key") else null
            val text = target?.let(textTargets::get)
            val number = target?.let(numberTargets::get)
            require(target == null || text != null || number != null) { "Read a text or number target, or supply a region" }
            val alphabet = if (arguments.has("alphabet")) OCRAlphabet.valueOf(arguments.getString("alphabet"))
                else text?.alphabet ?: OCRAlphabet.LATIN
            val minimum = if (arguments.has("minConfidence")) {
                val value = arguments.get("minConfidence")
                require(value is Number && value.toDouble().isFinite() && value.toDouble() in 0.0..1.0) { "OCR confidence must be from zero through one" }
                value.toDouble()
            } else number?.minConfidence?.div(100.0) ?: 0.0
            val layout = resolveScreenLayout(arguments, dimensions.x, dimensions.y, referenceLayout)
            val region = if (arguments.has("region")) actualScreenRegion(arguments.get("region"), dimensions.x, dimensions.y)
                else if (text != null) layout.region(text.area?.let { Rect(it.left, it.top, it.right, it.bottom) }, text.frameWidth, text.frameHeight)
                else if (number != null) layout.region(number.area.let { Rect(it.left, it.top, it.right, it.bottom) }, number.frameWidth, number.frameHeight)
                else Rect(layout.viewport)
            val inputScale = resolveScreenOcrInputScale(arguments, region.width(), region.height())
            val retained = if (arguments.has("frame")) retainedFrames.get(arguments.getString("frame")) else null
            check(initialized) { "The screen session is not ready" }
            ensureOcrAlphabet(alphabet)
            val result = withScreenFrame("advanced:read-text", retained) { engine, frame ->
                val blocks = if (inputScale == 1.0) engine.readText(alphabet.name, region)
                    else engine.readText(alphabet.name, region, inputScale)
                check(blocks.size <= 512) { "Too many OCR blocks; read a smaller region" }
                val readings = JSONArray()
                var length = 0
                var wordCount = 0
                var wordLength = 0
                for (block in blocks) {
                    detectionCheckpoint()
                    check(block.confidence.isFinite() && block.confidence in 0.0..1.0 && !block.bounds.isEmpty && region.contains(block.bounds)) {
                        "The OCR engine returned an invalid text observation"
                    }
                    length += block.text.length
                    check(length <= 128_000) { "Too much OCR text; read a smaller region" }
                    wordCount += block.words.size
                    check(wordCount <= 4096) { "Too many OCR words; read a smaller region" }
                    if (block.text.isBlank() || block.confidence < minimum) continue
                    val observation = JSONObject().put("text", block.text).put("confidence", block.confidence)
                        .put("left", block.bounds.left).put("top", block.bounds.top)
                        .put("right", block.bounds.right).put("bottom", block.bounds.bottom)
                    if (block.words.isNotEmpty()) {
                        val words = JSONArray()
                        for (word in block.words) {
                            detectionCheckpoint()
                            check(word.words.isEmpty() && word.text.isNotBlank() && word.confidence.isFinite() &&
                                word.confidence in 0.0..1.0 && !word.bounds.isEmpty && block.bounds.contains(word.bounds)) {
                                "The OCR engine returned an invalid word observation"
                            }
                            wordLength += word.text.length
                            check(wordLength <= 128_000) { "Too much OCR word text; read a smaller region" }
                            words.put(JSONObject().put("text", word.text).put("confidence", word.confidence)
                                .put("left", word.bounds.left).put("top", word.bounds.top)
                                .put("right", word.bounds.right).put("bottom", word.bounds.bottom))
                        }
                        observation.put("words", words)
                    }
                    readings.put(observation)
                }
                JSONObject().put("width", frame.width).put("height", frame.height).put("blocks", readings)
                    .put("alphabet", alphabet.name.lowercase())
                    .put("numberFormat", number?.numberFormat?.name?.lowercase() ?: "auto")
            }
            detectionCheckpoint()
            result.toString().also {
                // Messenger transports UTF-16 strings. Fail this read explicitly before
                // a large word-rich observation can exhaust the shared Binder buffer.
                check(it.length <= 240_000) { "The OCR observation is too large; read a smaller region" }
            }
        }
    }

    private suspend fun findImages(arguments: JSONObject): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            detectionCheckpoint()
            val check = resolveScoredImageCheck(arguments)
            val retained = check.options.frameId?.let(retainedFrames::get)
            val matches = withScreenFrame("advanced:find:${check.options.target}", retained) { engine, frame ->
                JSONObject().put("width", frame.width).put("height", frame.height).put("matches", imageSearchHits(engine, check))
            }
            detectionCheckpoint()
            matches.toString()
        }
    }

    private data class ScoredImageCheck(val target: Bitmap, val options: ScreenImageSearchOptions, val mask: ImageMatchMask?)

    private fun ownedImage(arguments: JSONObject): Bitmap {
        val id = arguments.opt("target") as? String ?: error("An image search needs a target key.")
        return imageBitmap(id)
    }

    private fun imageBitmap(id: String): Bitmap = capturedImages.get(id)?.bitmap ?: targets[id]
        ?: throw IllegalArgumentException("Unknown owned or captured image: $id")

    private fun imageGeometry(id: String) = capturedImages.get(id)?.geometry ?: targetGeometry[id]

    private fun resolveScoredImageCheck(arguments: JSONObject): ScoredImageCheck {
        val target = ownedImage(arguments)
        val id = arguments.getString("target")
        val options = resolveScreenImageSearch(arguments, imageGeometry(id), target.width, target.height,
            dimensions.x, dimensions.y, referenceLayout, ::rotatedTemplateSize)
        return ScoredImageCheck(target, options, resolveImageMask(arguments, options.width, options.height, dimensions.x, dimensions.y))
    }

    private fun rotatedTemplateSize(width: Int, height: Int, rotation: Double): Point {
        checkScreenSession()
        check(initialized) { "The screen session is not ready." }
        return checkNotNull(detector) { "The image engine is unavailable" }.rotatedTemplateSize(width, height, rotation)
    }

    /** Masks use their own geometry and preprocessing; matching controls and nested masks are irrelevant. */
    private fun resolveImageMask(arguments: JSONObject, imageWidth: Int, imageHeight: Int, frameWidth: Int, frameHeight: Int): ImageMatchMask? {
        if (!arguments.has("mask") || arguments.isNull("mask")) return null
        val mask = arguments.get("mask") as? JSONObject ?: throw IllegalArgumentException("A mask needs image geometry")
        val keys = mask.keys().asSequence().toSet()
        require(keys.containsAll(setOf("target", "scale")) && keys.all { it in setOf("target", "scale", "scale_x", "scale_y", "rotation", "layout", "grayscale", "threshold") }) {
            "A mask accepts an owned target, scale and optional axis scales, rotation, layout, grayscale or threshold"
        }
        val bitmap = ownedImage(mask)
        val grayscale = if (mask.has("grayscale")) {
            mask.get("grayscale") as? Boolean ?: throw IllegalArgumentException("Mask grayscale must be a boolean")
        } else false
        val size = resolveScreenTemplateGeometry(mask, imageGeometry(mask.getString("target")),
            bitmap.width, bitmap.height, frameWidth, frameHeight, referenceLayout, ::rotatedTemplateSize)
        require(size.width == imageWidth && size.height == imageHeight) {
            "The transformed mask must have the same width and height as its image template"
        }
        return ImageMatchMask(bitmap, grayscale, resolveScreenImageThreshold(mask), size.scaledWidth, size.scaledHeight, size.rotation)
    }

    private suspend fun templateSize(arguments: JSONObject): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            detectionCheckpoint()
            check(initialized) { "The screen session is not ready." }
            val keys = arguments.keys().asSequence().toSet()
            require(keys.containsAll(setOf("target", "scale")) && keys.all { it in setOf("target", "scale", "scale_x", "scale_y", "rotation", "layout", "frame", "mask") }) {
                "Template inspection accepts a target, scale and optional axis scales, rotation, layout, mask or Frame."
            }
            val target = ownedImage(arguments)
            val frame = if (arguments.has("frame")) retainedFrames.get(
                arguments.get("frame") as? String ?: error("Invalid Frame ID.")) else null
            val width = frame?.width ?: dimensions.x
            val height = frame?.height ?: dimensions.y
            val size = resolveScreenTemplateGeometry(arguments, imageGeometry(arguments.getString("target")),
                target.width, target.height, width, height, referenceLayout, ::rotatedTemplateSize)
            resolveImageMask(arguments, size.width, size.height, width, height)
            detectionCheckpoint()
            JSONObject().put("width", size.width).put("height", size.height)
                .put("frameWidth", width).put("frameHeight", height).toString()
        }
    }

    /** Individual and multi-template searches share matching and result validation. */
    private suspend fun imageSearchHits(engine: ImageDetector, search: ScoredImageCheck): JSONArray {
        detectionCheckpoint()
        val options = search.options
        val results = if (options.region.width() < options.width || options.region.height() < options.height) emptyList()
            else engine.findImages(search.target, options.scaledWidth, options.scaledHeight, options.region,
                options.similarity, options.colorTolerance, options.limit, options.method, options.grayscale, search.mask,
                options.threshold, options.rotation)
        check(results.size <= options.limit) { "The engine returned too many image results." }
        val hits = JSONArray()
        for (result in results) {
            detectionCheckpoint()
            val left = result.position.x - result.size.x / 2
            val top = result.position.y - result.size.y / 2
            val bounds = Rect(left, top, left + result.size.x, top + result.size.y)
            check(result.isDetected && result.confidenceRate.isFinite() && result.confidenceRate >= options.similarity &&
                result.confidenceRate <= 1 && result.size.x == options.width && result.size.y == options.height &&
                options.region.contains(bounds)) { "The engine returned invalid image match data." }
            hits.put(JSONObject().put("left", left).put("top", top).put("right", bounds.right)
                .put("bottom", bounds.bottom).put("score", result.confidenceRate))
        }
        return hits
    }

    /** Validate the complete ordered query, then pin exactly one current/retained picture. */
    private suspend fun findImageSet(arguments: JSONObject): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            detectionCheckpoint()
            require(arguments.keys().asSequence().toSet().let { it == setOf("images") || it == setOf("images", "frame") }) {
                "Multi-template search accepts images and an optional Frame"
            }
            val images = arguments.get("images") as? JSONArray ?: error("Images must be a list of search specifications")
            require(images.length() in 1..MAX_COMBINED_IMAGE_CHECKS) { "Search from 1 to $MAX_COMBINED_IMAGE_CHECKS images" }
            val checks = (0 until images.length()).map { index ->
                val spec = images.get(index) as? JSONObject ?: error("Invalid image search specification")
                require(!spec.has("frame")) { "A multi-template search has one shared Frame" }
                resolveScoredImageCheck(spec).also { require(it.options.limit == 1) { "Search one occurrence per input image" } }
            }
            val retained = if (arguments.has("frame")) retainedFrames.get(
                arguments.get("frame") as? String ?: error("Invalid Frame ID.")) else null
            val result = withScreenFrame("advanced:find-image-set", retained) { engine, frame ->
                val hits = JSONArray()
                checks.forEach { check -> hits.put(imageSearchHits(engine, check).optJSONObject(0) ?: JSONObject.NULL) }
                JSONObject().put("width", frame.width).put("height", frame.height).put("matches", hits)
            }
            detectionCheckpoint()
            result.toString()
        }
    }

    /** Atomically publish an independent region copy; saved assets and retained Frames stay untouched. */
    private suspend fun captureTemplate(arguments: JSONObject): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            detectionCheckpoint()
            check(initialized) { "The screen session is not ready." }
            val keys = arguments.keys().asSequence().toSet()
            require("target" in keys && keys.all { it in setOf("target", "region", "frame") }) {
                "Image capture accepts a name, an optional region and an optional Frame."
            }
            val name = arguments.get("target") as? String ?: error("A captured image needs a name.")
            RunImageTemplates.validateName(name)
            require(name !in colorTargets && name !in textTargets && name !in numberTargets) {
                "A captured image cannot replace a color, text or number target."
            }
            val retained = if (arguments.has("frame")) retainedFrames.get(
                arguments.get("frame") as? String ?: error("Invalid Frame ID.")) else null
            val width = retained?.width ?: dimensions.x
            val height = retained?.height ?: dimensions.y
            val crop = if (arguments.has("region")) actualScreenRegion(arguments.get("region"), width, height)
                else Rect(0, 0, width, height)
            capturedImages.checkCapacity(name, crop.width(), crop.height())
            val frame = retained ?: acquireScreenFrame()
            try {
                // Always allocate independent storage, including a full-frame crop.
                // Closing its source Frame must never release this named image.
                val owned = Bitmap.createBitmap(crop.width(), crop.height(), Bitmap.Config.ARGB_8888)
                var adopted = false
                try {
                    Canvas(owned).drawBitmap(frame, crop, Rect(0, 0, crop.width(), crop.height()), null)
                    detectionCheckpoint()
                    capturedImages.adopt(name, owned, width, height, crop)
                    adopted = true
                    captureCatalog(JSONObject().put("target", name).put("width", owned.width).put("height", owned.height)
                        .put("frameWidth", width).put("frameHeight", height)).toString()
                } finally {
                    if (!adopted) owned.recycle()
                }
            } finally {
                if (retained == null) frame.recycle()
            }
        }
    }

    private suspend fun clearTemplate(arguments: JSONObject): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            detectionCheckpoint()
            check(initialized) { "The screen session is not ready." }
            require(arguments.keys().asSequence().toSet() == setOf("target")) {
                "Clearing a run-local image needs only its name."
            }
            val name = arguments.get("target") as? String ?: error("A captured image needs a name.")
            captureCatalog(JSONObject().put("cleared", capturedImages.clear(name))).toString()
        }
    }

    /** Snapshot under nativeMutex so late replies cannot resurrect cleared names in the worker. */
    private fun captureCatalog(result: JSONObject): JSONObject {
        val catalog = capturedImages.catalog()
        return result.put("captureGeneration", catalog.generation).put("capturedNames", JSONArray(catalog.names))
    }

    /** Retained copies never hold the recorder or detector while the author inspects them. */
    private suspend fun frameOperation(operation: String, arguments: JSONObject): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            val keys = if (operation == "frame_pixels") setOf("frame", "points") else setOf("frame")
            require(arguments.keys().asSequence().toSet() == keys) { "Unsupported Frame request options." }
            val id = arguments.get("frame") as? String ?: error("A Frame request needs a frame ID.")
            RetainedScreenFrames.validateId(id)
            // Release must remain available during cancellation cleanup. Session close
            // also releases everything if the worker/transport is no longer available.
            if (operation == "release_frame") {
                retainedFrames.release(id)
                return@withLock JSONObject().put("released", true).toString()
            }
            detectionCheckpoint()
            check(initialized) { "The screen session is not ready." }
            if (operation == "capture_frame") {
                retainedFrames.checkCapacity(id, dimensions.x, dimensions.y)
                val copy = acquireScreenFrame()
                var adopted = false
                try {
                    retainedFrames.adopt(id, copy)
                    adopted = true
                    detectionCheckpoint()
                    return@withLock JSONObject().put("frame", id).put("width", copy.width).put("height", copy.height).toString()
                } catch (error: Throwable) {
                    if (adopted) retainedFrames.release(id) else copy.recycle()
                    throw error
                }
            }
            val frame = retainedFrames.get(id)
            val positions = pixelPositions(arguments, frame.width, frame.height)
            JSONObject().put("colors", pixelColors(frame, positions)).toString()
        }
    }

    /** Live reads own one temporary picture, without occupying a retained Frame slot or native pin. */
    private suspend fun screenPixels(arguments: JSONObject): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            require(arguments.keys().asSequence().toSet() == setOf("points")) { "Unsupported pixel read options." }
            detectionCheckpoint()
            check(initialized) { "The screen session is not ready." }
            // Reject the entire batch before copying any screenshot.
            val positions = pixelPositions(arguments, dimensions.x, dimensions.y)
            val frame = acquireScreenFrame()
            try {
                JSONObject().put("width", frame.width).put("height", frame.height)
                    .put("colors", pixelColors(frame, positions)).toString()
            } finally {
                frame.recycle()
            }
        }
    }

    private fun pixelPositions(arguments: JSONObject, width: Int, height: Int): List<Pair<Int, Int>> {
        val points = arguments.get("points") as? JSONArray ?: error("Pixel positions must be a list.")
        require(points.length() in 1..1024) { "Read from 1 to 1024 pixels at a time." }
        return (0 until points.length()).map { index ->
            val point = points.get(index) as? JSONArray ?: error("A pixel position needs x and y.")
            require(point.length() == 2) { "A pixel position needs exactly x and y." }
            fun coordinate(axis: Int, limit: Int): Int {
                val value = point.get(axis)
                require(value is Int || value is Long) { "Pixel indices must be whole numbers." }
                val number = (value as Number).toLong()
                require(number in 0 until limit.toLong()) { "Pixel indices must be inside the picture." }
                return number.toInt()
            }
            coordinate(0, width) to coordinate(1, height)
        }
    }

    private suspend fun pixelColors(frame: Bitmap, positions: List<Pair<Int, Int>>): JSONArray {
        val colors = JSONArray()
        for ((x, y) in positions) {
            detectionCheckpoint()
            colors.put(frame.getPixel(x, y) and 0x00FFFFFF)
        }
        detectionCheckpoint()
        return colors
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
            val bitmap = checkNotNull(BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 },
            )) { "The image asset for '$id' could not be decoded." }
            targets[id] = bitmap
            // Fail before launching Python if the asset and its recorded geometry disagree.
            val geometry = targetGeometry[id]
            resolveScreenProofImageSearch(JSONObject(), geometry, geometry?.frameWidth ?: dimensions.x, geometry?.frameHeight ?: dimensions.y,
                bitmap.width, bitmap.height, area)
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
            detectionCheckpoint()
            val check = resolveImageCheck(targetName, arguments)
            val match = withScreenFrame("advanced-screen-proof:$targetName") { activeDetector, frame ->
                val result = activeDetector.detectImage(check.target, check.search.templateWidth, check.search.templateHeight,
                    check.search.area, check.threshold)
                imageMatch(result, frame, check)
            }
            detectionCheckpoint()
            JSONObject().put("match", match).toString()
        }
    }

    /** Validate the complete request before capturing, then search one frame for every alias. */
    private suspend fun detectImages(arguments: JSONObject): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            detectionCheckpoint()
            require(arguments.keys().asSequence().toSet() == setOf("images")) {
                "A combined image request must contain only its images."
            }
            val images = arguments.get("images") as? JSONObject
                ?: throw IllegalArgumentException("Combined images must be an object of named image checks.")
            require(images.length() in 1..MAX_COMBINED_IMAGE_CHECKS) {
                "A combined image request needs from 1 to $MAX_COMBINED_IMAGE_CHECKS image checks."
            }
            val checks = images.keys().asSequence().map { alias ->
                require(alias.isNotEmpty()) { "An image check alias must be nonempty." }
                val options = images.get(alias) as? JSONObject
                    ?: throw IllegalArgumentException("Image check '$alias' must be an object.")
                val targetName = options.opt("target") as? String
                    ?: throw IllegalArgumentException("Image check '$alias' needs an owned target ID.")
                alias to resolveImageCheck(targetName, options)
            }.toList()
            val matches = withScreenFrame("advanced-screen-proof:combined") { activeDetector, frame ->
                JSONObject().apply {
                    for ((alias, check) in checks) {
                        detectionCheckpoint()
                        val result = activeDetector.detectImage(check.target, check.search.templateWidth, check.search.templateHeight,
                            check.search.area, check.threshold)
                        put(alias, imageMatch(result, frame, check))
                    }
                }
            }
            detectionCheckpoint()
            JSONObject().put("matches", matches).toString()
        }
    }

    private fun resolveImageCheck(targetName: String, arguments: JSONObject): ImageCheck {
        require(arguments.keys().asSequence().all { it == "target" || it == "threshold" || it == "region" || it == "layout" }) {
            "An image check contains an unsupported option."
        }
        val target = imageBitmap(targetName)
        return ImageCheck(
            target = target,
            threshold = resolveScreenProofImageThreshold(arguments, targetThresholds[targetName] ?: AdvancedImageTarget.DEFAULT_THRESHOLD),
            search = resolveScreenProofImageSearch(arguments, imageGeometry(targetName), dimensions.x, dimensions.y,
                target.width, target.height, area, referenceLayout),
        )
    }

    private suspend fun detectColor(arguments: JSONObject): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            detectionCheckpoint()
            val check = resolveColorCheck(arguments)
            val match = withScreenFrame("advanced-screen-proof:color") { activeDetector, frame ->
                colorMatch(activeDetector.detectColor(check.color, check.area, check.threshold), frame, check)
            }
            detectionCheckpoint()
            JSONObject().put("match", match).toString()
        }
    }

    private suspend fun detectText(arguments: JSONObject): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            detectionCheckpoint()
            val check = resolveTextCheck(arguments)
            val match = withScreenFrame("advanced-screen-proof:text") { activeDetector, frame ->
                textMatch(activeDetector.detectText(check.text, check.recognitionModelId, check.area, check.minSimilarity), frame, check)
            }
            detectionCheckpoint()
            JSONObject().put("match", match).toString()
        }
    }

    private suspend fun detectNumber(arguments: JSONObject): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            detectionCheckpoint()
            val target = resolveNumberCheck(arguments)
            val match = withScreenFrame("advanced:number") { activeDetector, frame ->
                numberMatch(activeDetector, frame, target)
            }
            detectionCheckpoint()
            JSONObject().put("match", match).toString()
        }
    }

    private fun resolveNumberCheck(arguments: JSONObject): AdvancedNumberTarget {
        require(arguments.keys().asSequence().all { it in setOf("target", "region", "layout") }) { "A number check accepts target, region and layout." }
        val id = arguments.get("target") as? String ?: throw IllegalArgumentException("Invalid number target ID")
        val target = numberTargets[id] ?: throw IllegalArgumentException("Unknown number target: $id")
        validateAdvancedNumberTarget(target)
        val layout = resolveScreenLayout(arguments, dimensions.x, dimensions.y, referenceLayout)
        val area = if (arguments.has("region")) actualScreenRegion(arguments.get("region"), dimensions.x, dimensions.y)
            else layout.region(target.area.let { Rect(it.left, it.top, it.right, it.bottom) }, target.frameWidth, target.frameHeight)
        return target.copy(frameWidth = dimensions.x, frameHeight = dimensions.y,
            area = io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect(area.left, area.top, area.right, area.bottom))
    }

    private fun numberMatch(detector: ImageDetector, frame: Bitmap, target: AdvancedNumberTarget): Any {
        val area = target.area.let { Rect(it.left, it.top, it.right, it.bottom) }
        val result = detector.detectNumber(area, target.minConfidence, target.numberFormat)
        if (!result.isDetected) return JSONObject.NULL
        val number = checkNotNull(result.numberDetected) { "Number detection returned no numeric value" }
        check(number.isFinite() && result.confidenceRate.isFinite() &&
            result.confidenceRate in target.minConfidence.toDouble()..100.0 &&
            area.contains(result.position.x, result.position.y)) { "Number detection returned an invalid observation" }
        if (!target.accepts(number)) return JSONObject.NULL
        return JSONObject().put("x", result.position.x).put("y", result.position.y)
            .put("frameWidth", frame.width).put("frameHeight", frame.height)
            .put("number", number).put("confidence", result.confidenceRate)
    }

    /** Mixed conditions are one observation: every check uses the same acquired and pinned frame. */
    private suspend fun detectScreen(arguments: JSONObject): String = withContext(nativeDispatcher) {
        nativeMutex.withLock {
            detectionCheckpoint()
            require(arguments.keys().asSequence().toSet() == setOf("checks")) {
                "A combined screen request must contain only its checks."
            }
            val definitions = arguments.get("checks") as? JSONObject
                ?: throw IllegalArgumentException("Screen checks must be an object of named checks.")
            require(definitions.length() in 1..MAX_COMBINED_IMAGE_CHECKS) {
                "A combined screen request needs from 1 to $MAX_COMBINED_IMAGE_CHECKS checks."
            }
            val checks = definitions.keys().asSequence().map { alias ->
                require(alias.isNotEmpty()) { "A screen check alias must be nonempty." }
                val definition = definitions.get(alias) as? JSONObject
                    ?: throw IllegalArgumentException("Screen check '$alias' must be an object.")
                require(definition.keys().asSequence().all {
                    it == "kind" || it == "target" || it == "threshold" || it == "min_similarity" || it == "region" || it == "layout"
                }) { "Screen check '$alias' contains an unsupported option." }
                val kind = definition.opt("kind") as? String
                    ?: throw IllegalArgumentException("Screen check '$alias' needs an image, color, text or number kind.")
                val options = JSONObject().apply {
                    definition.keys().asSequence().filter { it != "kind" }.forEach { put(it, definition.get(it)) }
                }
                val check = when (kind) {
                    "image" -> {
                        val target = options.opt("target") as? String
                            ?: throw IllegalArgumentException("Screen check '$alias' needs an owned target ID.")
                        ScreenCheck.Image(resolveImageCheck(target, options))
                    }
                    "color" -> ScreenCheck.Color(resolveColorCheck(options))
                    "text" -> ScreenCheck.Text(resolveTextCheck(options))
                    "number" -> ScreenCheck.Number(resolveNumberCheck(options))
                    else -> throw IllegalArgumentException("Unknown screen check kind: $kind")
                }
                alias to check
            }.toList()
            val matches = withScreenFrame("advanced-screen-proof:screen") { activeDetector, frame ->
                JSONObject().apply {
                    checks.forEach { (alias, check) ->
                        detectionCheckpoint()
                        put(alias, when (check) {
                            is ScreenCheck.Number -> numberMatch(activeDetector, frame, check.value)
                            is ScreenCheck.Image -> check.value.let { image ->
                                imageMatch(activeDetector.detectImage(image.target, image.search.templateWidth,
                                    image.search.templateHeight, image.search.area, image.threshold), frame, image)
                            }
                            is ScreenCheck.Color -> check.value.let { color ->
                                colorMatch(activeDetector.detectColor(color.color, color.area, color.threshold), frame, color)
                            }
                            is ScreenCheck.Text -> check.value.let { text ->
                                textMatch(activeDetector.detectText(text.text, text.recognitionModelId, text.area,
                                    text.minSimilarity), frame, text)
                            }
                        })
                    }
                }
            }
            detectionCheckpoint()
            JSONObject().put("matches", matches).toString()
        }
    }

    private fun resolveColorCheck(arguments: JSONObject): ScreenProofColorSearch {
        require(arguments.keys().asSequence().all { it == "target" || it == "threshold" || it == "region" || it == "layout" }) {
            "A color check contains an unsupported option."
        }
        val targetName = arguments.opt("target") as? String
            ?: throw IllegalArgumentException("A color check needs an owned target ID.")
        val target = colorTargets[targetName] ?: throw IllegalArgumentException("Unknown color target: $targetName")
        return resolveScreenProofColorSearch(arguments, target, dimensions.x, dimensions.y, referenceLayout)
    }

    private fun resolveTextCheck(arguments: JSONObject): ScreenProofTextSearch {
        require(arguments.keys().asSequence().all { it == "target" || it == "min_similarity" || it == "region" || it == "layout" }) {
            "A text check contains an unsupported option."
        }
        val targetName = arguments.opt("target") as? String
            ?: throw IllegalArgumentException("A text check needs an owned target ID.")
        val target = textTargets[targetName] ?: throw IllegalArgumentException("Unknown text target: $targetName")
        return resolveScreenProofTextSearch(arguments, target, dimensions.x, dimensions.y, referenceLayout)
    }

    private suspend fun detectionCheckpoint() {
        currentCoroutineContext().ensureActive()
        checkScreenSession()
    }

    /** Geometry resolvers are synchronous; their native callbacks still reject invalidated sessions. */
    private fun checkScreenSession() {
        ensureSessionUsable()
        check(!closed) { "The diagnostic screen session has ended." }
    }

    /** Caller holds nativeMutex. Live observations own pixels; explicit Frames keep their ownership. */
    private suspend fun <T> withScreenFrame(
        metadata: String,
        retained: Bitmap? = null,
        detect: suspend (ImageDetector, Bitmap) -> T,
    ): T {
        check(initialized) { "The image detection engine is not ready." }
        val activeDetector = checkNotNull(detector) { "The image detection engine is not ready." }
        val frame = retained ?: acquireScreenFrame()
        return try {
            // The native implementation pins the bitmap during setup. Attempt its release
            // even if setup itself throws after obtaining that pin.
            activeDetector.setScreenBitmap(frame, metadata)
            detect(activeDetector, frame)
        } finally {
            try {
                activeDetector.releaseScreenBitmap(frame)
            } finally {
                if (retained == null) frame.recycle()
            }
        }
    }

    /** Only use while holding nativeMutex. Caller owns the returned pixels. */
    private suspend fun acquireScreenFrame(): Bitmap {
        val frame = checkNotNull(recorder.acquireLatestBitmapCopy()) { "Screen capture did not provide a frame." }
        try {
            check(frame.width == dimensions.x && frame.height == dimensions.y) {
                "Capture geometry changed; start the macro again."
            }
            detectionCheckpoint()
            return frame
        } catch (error: Throwable) {
            frame.recycle()
            throw error
        }
    }

    private fun imageMatch(result: DetectionResult, frame: Bitmap, image: ImageCheck): Any {
        if (!result.isDetected) return JSONObject.NULL
        check(image.search.area.contains(result.position.x, result.position.y)) {
            "The image engine returned a position outside the requested search region."
        }
        return JSONObject()
            .put("x", result.position.x).put("y", result.position.y)
            .put("frameWidth", frame.width).put("frameHeight", frame.height)
            .put("threshold", image.threshold)
    }

    private data class ImageCheck(val target: Bitmap, val threshold: Int, val search: ScreenProofImageSearch)

    private sealed interface ScreenCheck {
        data class Image(val value: ImageCheck) : ScreenCheck
        data class Color(val value: ScreenProofColorSearch) : ScreenCheck
        data class Text(val value: ScreenProofTextSearch) : ScreenCheck
        data class Number(val value: AdvancedNumberTarget) : ScreenCheck
    }

    private fun colorMatch(result: DetectionResult, frame: Bitmap, color: ScreenProofColorSearch): Any {
        if (!result.isDetected) return JSONObject.NULL
        check(color.area.contains(result.position.x, result.position.y)) {
            "The color engine returned a position outside the requested region."
        }
        return JSONObject().put("x", result.position.x).put("y", result.position.y)
            .put("frameWidth", frame.width).put("frameHeight", frame.height).put("threshold", color.threshold)
    }

    private fun textMatch(result: DetectionResult, frame: Bitmap, text: ScreenProofTextSearch): Any {
        if (!result.isDetected) return JSONObject.NULL
        check(text.area.contains(result.position.x, result.position.y)) {
            "The text engine returned a position outside the requested region."
        }
        check(result.confidenceRate.isFinite() && result.confidenceRate in 0.0..100.0 &&
            result.confidenceRate >= text.minSimilarity
        ) { "The text engine returned an invalid similarity score." }
        return JSONObject().put("x", result.position.x).put("y", result.position.y)
            .put("frameWidth", frame.width).put("frameHeight", frame.height)
            .put("minSimilarity", text.minSimilarity).put("similarity", result.confidenceRate)
    }

    private suspend fun gesture(options: ScreenProofGestureOptions): String = gestureMutex.withLock {
        withContext(Dispatchers.Main.immediate) {
            check(!gestureReleaseFailed) { "A continued gesture could not be released; reload the macro before more input." }
            val submittingContext = currentCoroutineContext()
            submittingContext.ensureActive()
            ensureSessionUsable()
            check(!closed) { "The screen session has ended." }
            val gesture = GestureDescription.Builder().addStroke(
                GestureDescription.StrokeDescription(Path().apply {
                    moveTo(options.startX.toFloat(), options.startY.toFloat())
                    if (options.isSwipe) lineTo(options.endX.toFloat(), options.endY.toFloat())
                }, 0L, options.durationMs)
            ).build()
            // Cancellation cannot retract a stroke already submitted to Android. Keep the action lane
            // occupied until its real callback/deadline, then propagate cancellation to the requester.
            val completed = withContext(NonCancellable) {
                submittingContext.ensureActive()
                ensureSessionUsable()
                check(!closed) { "The screen session has ended." }
                actions.dispatchGestureResult(gesture)
            }
            submittingContext.ensureActive()
            ensureSessionUsable()
            check(!closed) { "The screen session has ended." }
            check(completed) { "Android did not complete the ${if (options.isSwipe) "swipe" else "tap"}." }
            JSONObject().put("completed", true).toString()
        }
    }

    private suspend fun dispatchRecordedGesture(gesture: GestureDescription): String = gestureMutex.withLock {
        withContext(Dispatchers.Main.immediate) {
            check(!gestureReleaseFailed) { "A continued gesture could not be released; reload the macro before more input." }
            val submittingContext = currentCoroutineContext()
            submittingContext.ensureActive()
            ensureSessionUsable()
            check(!closed) { "The screen session has ended." }
            val completed = withContext(NonCancellable) {
                submittingContext.ensureActive()
                ensureSessionUsable()
                actions.dispatchGestureResult(gesture)
            }
            submittingContext.ensureActive()
            ensureSessionUsable()
            check(completed) { "Android did not complete the recorded gesture." }
            JSONObject().put("completed", true).toString()
        }
    }

    private suspend fun timedSwipe(plan: TimedSwipePlan): String = gestureMutex.withLock {
        withContext(Dispatchers.Main.immediate) {
            check(!gestureReleaseFailed) { "A continued gesture could not be released; reload the macro before more input." }
            dispatchTimedSwipe(plan, actions::dispatchGestureResult, checkpoint = {
                ensureSessionUsable()
                check(!closed) { "The macro session has ended." }
            }, releaseFailed = { gestureReleaseFailed = true })
            JSONObject().put("completed", true).toString()
        }
    }

    suspend fun close() = withContext(NonCancellable + nativeDispatcher) {
        nativeMutex.withLock {
            if (closed) return@withLock
            closed = true
            retainedFrames.close()
            capturedImages.close()
            detector?.close()
            detector = null
            targets.values.forEach(Bitmap::recycle)
        }
    }

    private companion object {
        const val MAX_COMBINED_IMAGE_CHECKS = 64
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
