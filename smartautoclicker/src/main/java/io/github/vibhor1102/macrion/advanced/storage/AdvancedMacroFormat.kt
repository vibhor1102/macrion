/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRAlphabet
import io.github.vibhor1102.macrion.core.detection.NumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import java.io.ByteArrayOutputStream
import java.io.InputStream
import org.json.JSONArray
import org.json.JSONObject
import io.github.vibhor1102.macrion.advanced.project.PythonProjectSources

/** Shared validation and metadata for stored revisions and portable macro packages. */
internal object AdvancedMacroFormat {
    const val FORMAT_VERSION = 1
    const val MANIFEST_FILE = "manifest.json"
    const val SOURCE_FILE = "program.py"
    const val MAX_SOURCE_BYTES = PythonProjectSources.MAX_FILE_BYTES
    const val MAX_IMAGE_BYTES = 4 * 1024 * 1024
    const val MAX_TOTAL_IMAGE_BYTES = 16L * 1024 * 1024
    const val MAX_METADATA_BYTES = 256 * 1024
    const val MAX_SCREEN_TARGETS = 64
    private val KEY_PATTERN = Regex("[A-Za-z0-9_-]{1,64}")

    fun encodeDraftMetadata(draft: AdvancedMacroDraft): JSONObject =
        JSONObject().put("name", draft.name).put("showInputs", draft.showInputs)
            .also { if (draft.modules.isNotEmpty()) it.put("modules", JSONArray(draft.modules.keys.sorted())) }
            .also { metadata -> draft.referenceLayout?.let { metadata.put("referenceLayout", encodeReferenceLayout(it)) } }
            .put("imageTargets", JSONArray().also { images ->
                draft.imageTargets.forEach { target ->
                    images.put(JSONObject().put("id", target.id).put("name", target.name)
                        .put("threshold", target.threshold).also { image ->
                            target.geometry?.let { image.put("geometry", encodeImageGeometry(it)) }
                        })
                }
            })
            .put("gestures", JSONArray().also { resources ->
                draft.gestures.forEach { resource -> resources.put(JSONObject().put("id", resource.id)
                    .put("name", resource.name).put("strokes", JSONArray(resource.strokes)).also { json ->
                        resource.geometry?.let { json.put("geometry", JSONObject()
                            .put("frameWidth", it.frameWidth).put("frameHeight", it.frameHeight)) }
                    }) }
            })
            .put("settings", encodeSettings(draft.settings))
            .put("colorTargets", JSONArray().also { colors ->
                draft.colorTargets.forEach { target ->
                    colors.put(JSONObject().put("id", target.id).put("name", target.name)
                        .put("rgb", target.rgb).put("frameWidth", target.frameWidth)
                        .put("frameHeight", target.frameHeight).put("area", encodeScreenRect(target.area))
                        .put("threshold", target.threshold))
                }
            })
            .put("textTargets", JSONArray().also { texts ->
                draft.textTargets.forEach { target ->
                    texts.put(JSONObject().put("id", target.id).put("name", target.name)
                        .put("text", target.text).put("frameWidth", target.frameWidth)
                        .put("frameHeight", target.frameHeight).put("alphabet", target.alphabet.name)
                        .put("minSimilarity", target.minSimilarity).also { text ->
                            target.area?.let { text.put("area", encodeScreenRect(it)) }
                        })
                }
            })
            .put("numberTargets", JSONArray().also { numbers ->
                draft.numberTargets.forEach { target ->
                    numbers.put(JSONObject().put("id", target.id).put("name", target.name)
                        .put("frameWidth", target.frameWidth).put("frameHeight", target.frameHeight)
                        .put("area", encodeScreenRect(target.area)).put("comparison", target.comparison.name)
                        .put("value", target.value).put("numberFormat", target.numberFormat.name)
                        .put("minConfidence", target.minConfidence))
                }
            })

    fun encodeReferenceLayout(layout: AdvancedReferenceLayout): JSONObject = JSONObject()
        .put("width", layout.width).put("height", layout.height).put("policy", layout.policy).put("anchor", layout.anchor)

    fun decodeModulePaths(metadata: JSONObject): List<String> {
        if (!metadata.has("modules")) return emptyList()
        val entries = metadata.get("modules") as? JSONArray ?: error("Invalid Python module list")
        require(entries.length() < PythonProjectSources.MAX_FILES) { "Too many Python files" }
        return (0 until entries.length()).map { index ->
            entries.get(index) as? String ?: error("A Python module needs a relative path")
        }.also { PythonProjectSources.validatePaths(it + SOURCE_FILE) }
    }

    fun decodeReferenceLayout(metadata: JSONObject): AdvancedReferenceLayout? {
        if (!metadata.has("referenceLayout")) return null
        val value = metadata.get("referenceLayout") as? JSONObject ?: error("Invalid reference layout")
        require(value.keys().asSequence().toSet() == setOf("width", "height", "policy", "anchor")) { "Invalid reference layout fields" }
        return AdvancedReferenceLayout(geometryInteger(value, "width"), geometryInteger(value, "height"),
            string(value, "policy"), string(value, "anchor")).also(::validateAdvancedReferenceLayout)
    }

    fun decodeGestures(metadata: JSONObject): List<AdvancedGestureResource> {
        if (!metadata.has("gestures")) return emptyList()
        val resources = metadata.getJSONArray("gestures")
        require(resources.length() <= 128) { "Too many gesture resources" }
        return (0 until resources.length()).map { index ->
            val resource = resources.getJSONObject(index)
            val geometry = if (!resource.has("geometry")) null else {
                val value = resource.get("geometry") as? JSONObject ?: error("Invalid gesture geometry")
                require(value.keys().asSequence().toSet() == setOf("frameWidth", "frameHeight")) { "Invalid gesture geometry fields" }
                AdvancedGestureGeometry(geometryInteger(value, "frameWidth"), geometryInteger(value, "frameHeight"))
            }
            AdvancedGestureResource(string(resource, "id"), string(resource, "name"), resource.getJSONArray("strokes").toString(), geometry)
        }.also { resourcesList ->
            require(resourcesList.map { it.id }.distinct().size == resourcesList.size) { "Duplicate gesture IDs" }
            resourcesList.forEach(::validateAdvancedGesture)
        }
    }

    fun decodeNumberTargets(metadata: JSONObject): List<AdvancedNumberTarget> {
        if (!metadata.has("numberTargets")) return emptyList()
        val numbers = metadata.get("numberTargets") as? JSONArray ?: throw IllegalArgumentException("Invalid number targets")
        require(numbers.length() <= MAX_SCREEN_TARGETS) { "Too many macro number targets" }
        return (0 until numbers.length()).map { index ->
            val number = numbers.getJSONObject(index)
            val value = number.get("value")
            require(value is Number) { "Number comparison value must be numeric" }
            AdvancedNumberTarget(
                id = string(number, "id"), name = string(number, "name"),
                frameWidth = geometryInteger(number, "frameWidth"), frameHeight = geometryInteger(number, "frameHeight"),
                area = decodeScreenRect(number.get("area"), "number region"),
                comparison = ComparisonOperation.valueOf(string(number, "comparison")),
                value = (value as Number).toDouble(), numberFormat = NumberFormatType.valueOf(string(number, "numberFormat")),
                minConfidence = geometryInteger(number, "minConfidence"),
            )
        }.also(::validateNumberTargets)
    }

    /** Text targets are additive format-one metadata; absent fields retain the alpha defaults. */
    fun decodeShowInputs(metadata: JSONObject): Boolean {
        if (!metadata.has("showInputs")) return false
        return metadata.get("showInputs") as? Boolean
            ?: throw IllegalArgumentException("Invalid Inputs toolbar preference")
    }

    fun decodeTextTargets(metadata: JSONObject): List<AdvancedTextTarget> {
        if (!metadata.has("textTargets")) return emptyList()
        val texts = metadata.get("textTargets")
        require(texts is JSONArray) { "Invalid text targets" }
        require(texts.length() <= MAX_SCREEN_TARGETS) { "Too many macro text targets" }
        return (0 until texts.length()).map { index ->
            val text = texts.getJSONObject(index)
            val area = if (!text.has("area")) null else {
                val rectangle = text.get("area")
                require(rectangle is JSONObject) { "Invalid text area" }
                AdvancedScreenRect(
                    textInteger(rectangle, "left"), textInteger(rectangle, "top"),
                    textInteger(rectangle, "right"), textInteger(rectangle, "bottom"),
                )
            }
            AdvancedTextTarget(
                id = string(text, "id"), name = string(text, "name"), text = string(text, "text"),
                frameWidth = textInteger(text, "frameWidth"),
                frameHeight = textInteger(text, "frameHeight"),
                area = area,
                alphabet = if (text.has("alphabet")) OCRAlphabet.valueOf(string(text, "alphabet"))
                    else OCRAlphabet.LATIN,
                minSimilarity = if (text.has("minSimilarity")) textInteger(text, "minSimilarity")
                    else AdvancedTextTarget.DEFAULT_MIN_SIMILARITY,
            )
        }.also(::validateTextTargets)
    }

    private fun textInteger(metadata: JSONObject, key: String): Int {
        require(metadata.has(key)) { "Missing text target $key" }
        val value = metadata.get(key)
        require(value is Int || value is Long) { "Text target $key must be a whole number" }
        val number = (value as Number).toLong()
        require(number in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "Text target $key is out of range" }
        return number.toInt()
    }

    /** Old format-one documents have no colors; explicit null never means an empty collection. */
    fun decodeColorTargets(metadata: JSONObject): List<AdvancedColorTarget> {
        if (!metadata.has("colorTargets")) return emptyList()
        val colors = metadata.get("colorTargets")
        require(colors is JSONArray) { "Invalid color targets" }
        require(colors.length() <= MAX_SCREEN_TARGETS) { "Too many macro color targets" }
        return (0 until colors.length()).map { index ->
            val color = colors.getJSONObject(index)
            val area = color.get("area")
            require(area is JSONObject) { "Invalid color area" }
            AdvancedColorTarget(
                id = string(color, "id"), name = string(color, "name"),
                rgb = colorInteger(color, "rgb"),
                frameWidth = colorInteger(color, "frameWidth"),
                frameHeight = colorInteger(color, "frameHeight"),
                area = AdvancedScreenRect(
                    colorInteger(area, "left"), colorInteger(area, "top"),
                    colorInteger(area, "right"), colorInteger(area, "bottom"),
                ),
                threshold = if (color.has("threshold")) colorInteger(color, "threshold")
                    else AdvancedColorTarget.DEFAULT_THRESHOLD,
            )
        }.also(::validateColorTargets)
    }

    private fun colorInteger(metadata: JSONObject, key: String): Int {
        require(metadata.has(key)) { "Missing color target $key" }
        val value = metadata.get(key)
        require(value is Int || value is Long) { "Color target $key must be a whole number" }
        val number = (value as Number).toLong()
        require(number in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "Color target $key is out of range" }
        return number.toInt()
    }

    /** Existing alpha metadata omitted this field and used the matcher's default of five. */
    fun decodeImageThreshold(metadata: JSONObject): Int {
        if (!metadata.has("threshold")) return AdvancedImageTarget.DEFAULT_THRESHOLD
        val value = metadata.get("threshold")
        require(value is Int || value is Long) { "An image threshold must be a whole number" }
        val threshold = (value as Number).toLong()
        require(threshold in AdvancedImageTarget.MIN_THRESHOLD.toLong()..AdvancedImageTarget.MAX_THRESHOLD.toLong()) {
            "An image threshold must be between ${AdvancedImageTarget.MIN_THRESHOLD} and ${AdvancedImageTarget.MAX_THRESHOLD}"
        }
        return threshold.toInt()
    }

    /** An absent geometry field retains legacy diagnostic behavior; explicit null is malformed. */
    fun decodeImageGeometry(metadata: JSONObject): AdvancedImageGeometry? {
        if (!metadata.has("geometry")) return null
        val geometry = metadata.get("geometry")
        require(geometry is JSONObject) { "Invalid image geometry" }
        require(geometry.has("captureArea")) { "Missing image capture area" }
        val search = if (!geometry.has("searchArea")) null else {
            decodeScreenRect(geometry.get("searchArea"), "search area")
        }
        return AdvancedImageGeometry(
            frameWidth = geometryInteger(geometry, "frameWidth"),
            frameHeight = geometryInteger(geometry, "frameHeight"),
            captureArea = decodeScreenRect(geometry.get("captureArea"), "capture area"),
            searchArea = search,
        ).also(::validateAdvancedImageGeometry)
    }

    private fun encodeImageGeometry(geometry: AdvancedImageGeometry): JSONObject = JSONObject()
        .put("frameWidth", geometry.frameWidth).put("frameHeight", geometry.frameHeight)
        .put("captureArea", encodeScreenRect(geometry.captureArea)).also { json ->
            geometry.searchArea?.let { json.put("searchArea", encodeScreenRect(it)) }
        }

    private fun encodeScreenRect(area: AdvancedScreenRect): JSONObject = JSONObject()
        .put("left", area.left).put("top", area.top).put("right", area.right).put("bottom", area.bottom)

    private fun decodeScreenRect(value: Any, label: String): AdvancedScreenRect {
        require(value is JSONObject) { "Invalid image $label" }
        return AdvancedScreenRect(
            left = geometryInteger(value, "left"), top = geometryInteger(value, "top"),
            right = geometryInteger(value, "right"), bottom = geometryInteger(value, "bottom"),
        )
    }

    private fun geometryInteger(metadata: JSONObject, key: String): Int {
        require(metadata.has(key)) { "Missing image geometry $key" }
        val value = metadata.get(key)
        require(value is Int || value is Long) { "Image geometry $key must be a whole number" }
        val number = (value as Number).toLong()
        require(number in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "Image geometry $key is out of range" }
        return number.toInt()
    }

    private fun encodeSettings(declarations: List<AdvancedSettingDeclaration>): JSONArray =
        JSONArray().also { settings ->
            declarations.forEach { setting ->
                settings.put(JSONObject().put("key", setting.key).put("name", setting.name)
                    .put("defaultValue", encodeValue(setting.defaultValue)))
            }
        }

    fun decodeSettings(json: JSONArray): List<AdvancedSettingDeclaration> {
        require(json.length() <= 128) { "Too many macro settings" }
        return (0 until json.length()).map { index ->
            val setting = json.getJSONObject(index)
            AdvancedSettingDeclaration(
                key = string(setting, "key"),
                name = string(setting, "name"),
                defaultValue = decodeValue(setting.getJSONObject("defaultValue")),
            )
        }
    }

    fun encodeValues(values: Map<String, AdvancedSettingValue>): JSONObject = JSONObject().also { json ->
        values.forEach { (key, value) -> json.put(key, encodeValue(value)) }
    }

    fun decodeValues(json: JSONObject): Map<String, AdvancedSettingValue> =
        json.keys().asSequence().associateWith { key ->
            validateKey(key)
            decodeValue(json.getJSONObject(key))
        }.also(::validatePersistedValues)

    private fun encodeValue(value: AdvancedSettingValue): JSONObject = JSONObject().apply {
        when (value) {
            is AdvancedSettingValue.BooleanValue -> put("type", "boolean").put("value", value.value)
            is AdvancedSettingValue.IntegerValue -> put("type", "integer").put("value", value.value)
            is AdvancedSettingValue.DecimalValue -> put("type", "decimal").put("value", value.value)
            is AdvancedSettingValue.TextValue -> put("type", "text").put("value", value.value)
        }
    }

    private fun decodeValue(json: JSONObject): AdvancedSettingValue {
        // JSONObject's convenience getters coerce strings and truncate decimal integers. Imported
        // metadata must retain the declared type rather than quietly changing an author's value.
        val value = json.get("value")
        return when (string(json, "type")) {
            "boolean" -> {
                require(value is Boolean) { "Invalid boolean setting value" }
                AdvancedSettingValue.BooleanValue(value)
            }
            "integer" -> {
                require(value is Int || value is Long) { "Invalid integer setting value" }
                AdvancedSettingValue.IntegerValue((value as Number).toLong())
            }
            "decimal" -> {
                require(value is Number) { "Invalid decimal setting value" }
                AdvancedSettingValue.DecimalValue(value.toDouble())
            }
            "text" -> {
                require(value is String) { "Invalid text setting value" }
                AdvancedSettingValue.TextValue(value)
            }
            else -> throw AdvancedMacroStorageException("Unsupported macro setting type")
        }.also(::validateValue)
    }

    fun validateDraft(draft: AdvancedMacroDraft) {
        draft.referenceLayout?.let(::validateAdvancedReferenceLayout)
        require(draft.name.isNotBlank() && draft.name.length <= 160) { "A macro needs a name of at most 160 characters" }
        require(SOURCE_FILE !in draft.modules) { "program.py belongs to the main source" }
        PythonProjectSources.validate(draft.pythonFiles())
        validateImageTargets(draft.imageTargets)
        validateColorTargets(draft.colorTargets)
        validateTextTargets(draft.textTargets)
        validateNumberTargets(draft.numberTargets)
        require(draft.gestures.size <= 128 && draft.gestures.map { it.id }.distinct().size == draft.gestures.size) { "Invalid gesture resources" }
        draft.gestures.forEach(::validateAdvancedGesture)
        val ids = draft.imageTargets.map { it.id } + draft.colorTargets.map { it.id } + draft.textTargets.map { it.id } + draft.numberTargets.map { it.id }
        require(ids.size <= MAX_SCREEN_TARGETS) { "A macro supports at most $MAX_SCREEN_TARGETS screen targets" }
        require(ids.distinct().size == ids.size) { "Duplicate screen target IDs" }
        validateSettingDeclarations(draft.settings)
        require(encodeDraftMetadata(draft).toString().toByteArray(Charsets.UTF_8).size <= MAX_METADATA_BYTES) {
            "Macro metadata is too large"
        }
    }

    /** Target forms and persistence validate the same owned asset and matcher limits. */
    fun validateImageTargets(targets: List<AdvancedImageTarget>) {
        require(targets.size <= MAX_SCREEN_TARGETS) { "Too many macro image targets" }
        require(targets.map { it.id }.distinct().size == targets.size) { "Duplicate image target IDs" }
        var totalImageBytes = 0L
        targets.forEach { target ->
            validateKey(target.id)
            require(target.name.isNotBlank() && target.name.length <= 160) { "Invalid image target name" }
            require(target.encodedImage.isNotEmpty() && target.encodedImage.size <= MAX_IMAGE_BYTES) { "Invalid image asset size" }
            require(target.threshold in AdvancedImageTarget.MIN_THRESHOLD..AdvancedImageTarget.MAX_THRESHOLD) {
                "An image threshold must be between ${AdvancedImageTarget.MIN_THRESHOLD} and ${AdvancedImageTarget.MAX_THRESHOLD}"
            }
            target.geometry?.let(::validateAdvancedImageGeometry)
            totalImageBytes += target.encodedImage.size
        }
        require(totalImageBytes <= MAX_TOTAL_IMAGE_BYTES) { "Macro image assets are too large" }
    }

    fun validateColorTargets(targets: List<AdvancedColorTarget>) {
        require(targets.size <= MAX_SCREEN_TARGETS) { "Too many macro color targets" }
        require(targets.map { it.id }.distinct().size == targets.size) { "Duplicate color target IDs" }
        targets.forEach(::validateAdvancedColorTarget)
    }

    fun validateTextTargets(targets: List<AdvancedTextTarget>) {
        require(targets.size <= MAX_SCREEN_TARGETS) { "Too many macro text targets" }
        require(targets.map { it.id }.distinct().size == targets.size) { "Duplicate text target IDs" }
        targets.forEach(::validateAdvancedTextTarget)
    }

    fun validateNumberTargets(targets: List<AdvancedNumberTarget>) {
        require(targets.size <= MAX_SCREEN_TARGETS) { "Too many macro number targets" }
        require(targets.map { it.id }.distinct().size == targets.size) { "Duplicate number target IDs" }
        targets.forEach(::validateAdvancedNumberTarget)
    }

    /** Declaration forms and storage share the same limits before a draft can be published. */
    fun validateSettingDeclarations(declarations: List<AdvancedSettingDeclaration>) {
        require(declarations.size <= 128) { "A macro supports at most 128 settings" }
        require(declarations.map { it.key }.distinct().size == declarations.size) { "Duplicate setting keys" }
        declarations.forEach { setting ->
            validateKey(setting.key)
            require(setting.name.isNotBlank() && setting.name.length <= 160) {
                "A setting needs a name of at most 160 characters"
            }
            validateValue(setting.defaultValue)
        }
        require(encodeSettings(declarations).toString().toByteArray(Charsets.UTF_8).size <= MAX_METADATA_BYTES) {
            "Macro settings metadata is too large"
        }
    }

    /** Historical removed/type-changed chosen values remain saved, but inactive for setting reads. */
    fun validatePersistedValues(values: Map<String, AdvancedSettingValue>) {
        values.forEach { (key, value) ->
            validateKey(key)
            validateValue(value)
        }
        require(encodeValues(values).toString().toByteArray(Charsets.UTF_8).size <= MAX_METADATA_BYTES) {
            "Macro settings metadata is too large"
        }
    }

    fun validateChosenValues(draft: AdvancedMacroDraft, values: Map<String, AdvancedSettingValue>) {
        validatePersistedValues(values)
        val declarations = draft.settings.associateBy { it.key }
        values.forEach { (key, value) ->
            val declaration = declarations[key] ?: throw IllegalArgumentException("Unknown macro setting: $key")
            require(value.matchesTypeOf(declaration.defaultValue)) { "Wrong value type for macro setting: $key" }
        }
    }

    private fun validateValue(value: AdvancedSettingValue) {
        when (value) {
            is AdvancedSettingValue.DecimalValue -> require(value.value.isFinite()) { "A setting number must be finite" }
            is AdvancedSettingValue.TextValue -> require(value.value.toByteArray(Charsets.UTF_8).size <= 8 * 1024) { "Setting text is too large" }
            else -> Unit
        }
    }

    fun validateKey(key: String) {
        require(KEY_PATTERN.matches(key)) { "Invalid target or setting key: $key" }
    }

    fun string(json: JSONObject, key: String): String {
        val value = json.get(key)
        require(value is String) { "Invalid macro metadata text: $key" }
        return value
    }

    fun readBounded(input: InputStream, limit: Int): ByteArray {
        val result = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return result.toByteArray()
            require(result.size().toLong() + count <= limit) { "Macro file is too large" }
            result.write(buffer, 0, count)
        }
    }
}
