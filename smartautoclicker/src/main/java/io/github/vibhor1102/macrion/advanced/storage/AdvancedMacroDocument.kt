/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRAlphabet

/** Authored content. Source is retained even when it is not currently valid Python. */
data class AdvancedMacroDraft(
    val name: String,
    val source: String,
    val imageTargets: List<AdvancedImageTarget> = emptyList(),
    val settings: List<AdvancedSettingDeclaration> = emptyList(),
    val colorTargets: List<AdvancedColorTarget> = emptyList(),
    val textTargets: List<AdvancedTextTarget> = emptyList(),
    val showInputs: Boolean = false,
    val numberTargets: List<AdvancedNumberTarget> = emptyList(),
    val gestures: List<AdvancedGestureResource> = emptyList(),
    val referenceLayout: AdvancedReferenceLayout? = null,
    /** Relative .py paths; program.py remains [source]. Every value is macro-owned. */
    val modules: Map<String, String> = emptyMap(),
)

fun AdvancedMacroDraft.pythonFiles(): Map<String, String> =
    modules + (io.github.vibhor1102.macrion.advanced.project.PythonProjectSources.ENTRY_POINT to source)

/** Saved reference geometry; current-device viewports belong to runtime Layout objects. */
data class AdvancedReferenceLayout(
    val width: Int, val height: Int, val policy: String = "shorter_edge", val anchor: String = "center",
)

fun validateAdvancedReferenceLayout(layout: AdvancedReferenceLayout) {
    require(layout.width > 0 && layout.height > 0) { "Reference dimensions must be positive" }
    require(layout.policy in setOf("shorter_edge", "fit")) { "Invalid reference scaling policy" }
    require(layout.anchor in setOf("center", "left", "right", "top", "bottom",
        "top_left", "top_right", "bottom_left", "bottom_right")) { "Invalid reference anchor" }
}

/** Old alpha documents can derive their reference from existing captured resources. */
fun AdvancedMacroDraft.effectiveReferenceLayout(): AdvancedReferenceLayout? = referenceLayout
    ?: imageTargets.firstNotNullOfOrNull { it.geometry }?.let { AdvancedReferenceLayout(it.frameWidth, it.frameHeight) }
    ?: colorTargets.firstOrNull()?.let { AdvancedReferenceLayout(it.frameWidth, it.frameHeight) }
    ?: textTargets.firstOrNull()?.let { AdvancedReferenceLayout(it.frameWidth, it.frameHeight) }
    ?: numberTargets.firstOrNull()?.let { AdvancedReferenceLayout(it.frameWidth, it.frameHeight) }
    ?: gestures.firstNotNullOfOrNull { it.geometry }?.let { AdvancedReferenceLayout(it.frameWidth, it.frameHeight) }

/** Establish once from screen tools; later captures never silently redefine authored coordinates. */
fun AdvancedMacroDraft.withReferenceDisplay(width: Int, height: Int): AdvancedMacroDraft =
    if (referenceLayout != null) this else copy(referenceLayout = effectiveReferenceLayout()
        ?: AdvancedReferenceLayout(width, height).also(::validateAdvancedReferenceLayout))

/** Image bytes belong to this macro, rather than a shared or externally referenced file. */
data class AdvancedImageTarget(
    val id: String,
    val name: String,
    val encodedImage: ByteArray,
    val threshold: Int = DEFAULT_THRESHOLD,
    /** Null is retained only for the initial controlled diagnostic targets. */
    val geometry: AdvancedImageGeometry? = null,
) {
    companion object {
        const val DEFAULT_THRESHOLD = 5
        const val MIN_THRESHOLD = 1
        const val MAX_THRESHOLD = 20
    }
}

/** Opaque RGB and a saved region in the target's capture reference space. */
data class AdvancedColorTarget(
    val id: String,
    val name: String,
    val rgb: Int,
    val frameWidth: Int,
    val frameHeight: Int,
    val area: AdvancedScreenRect,
    val threshold: Int = DEFAULT_THRESHOLD,
) {
    companion object {
        const val DEFAULT_THRESHOLD = 5
        const val MIN_THRESHOLD = 1
        const val MAX_THRESHOLD = 20
    }
}

/** Recognized text searched in an optional region recorded in capture reference space. */
data class AdvancedTextTarget(
    val id: String,
    val name: String,
    val text: String,
    val frameWidth: Int,
    val frameHeight: Int,
    val area: AdvancedScreenRect? = null,
    val alphabet: OCRAlphabet = OCRAlphabet.LATIN,
    val minSimilarity: Int = DEFAULT_MIN_SIMILARITY,
) {
    companion object {
        const val MAX_TEXT_LENGTH = 512
        const val DEFAULT_MIN_SIMILARITY = 90
        // Native recognition prunes below 80 and can stop its text-window search at 95.
        const val MIN_SIMILARITY = 80
        const val MAX_SIMILARITY = 95
    }
}

/** Forms and persistence share text limits, alphabet selection and exact reference coordinates. */
fun validateAdvancedTextTarget(target: AdvancedTextTarget) {
    AdvancedMacroFormat.validateKey(target.id)
    require(target.name.isNotBlank() && target.name.length <= 160) { "Invalid text target name" }
    require(target.text.isNotBlank() && target.text.length <= AdvancedTextTarget.MAX_TEXT_LENGTH &&
        '\u0000' !in target.text) {
        "A text target needs nonblank text of at most ${AdvancedTextTarget.MAX_TEXT_LENGTH} characters without NUL"
    }
    require(target.frameWidth > 0 && target.frameHeight > 0) {
        "Text reference frame dimensions must be positive"
    }
    target.area?.let { area ->
        require(area.left >= 0 && area.top >= 0 && area.right <= target.frameWidth &&
            area.bottom <= target.frameHeight && area.left < area.right && area.top < area.bottom) {
            "The text area must be a nonempty rectangle inside its reference frame"
        }
    }
    require(target.minSimilarity in AdvancedTextTarget.MIN_SIMILARITY..AdvancedTextTarget.MAX_SIMILARITY) {
        "Text similarity must be between ${AdvancedTextTarget.MIN_SIMILARITY} and ${AdvancedTextTarget.MAX_SIMILARITY}"
    }
}

/** Forms and persistence use the same native allowed-error threshold and reference coordinates. */
fun validateAdvancedColorTarget(target: AdvancedColorTarget) {
    AdvancedMacroFormat.validateKey(target.id)
    require(target.name.isNotBlank() && target.name.length <= 160) { "Invalid color target name" }
    require(target.rgb in 0..0xFFFFFF) { "A color target must contain opaque RGB between 0 and 0xFFFFFF" }
    require(target.frameWidth > 0 && target.frameHeight > 0) {
        "Color reference frame dimensions must be positive"
    }
    val area = target.area
    require(area.left >= 0 && area.top >= 0 && area.right <= target.frameWidth &&
        area.bottom <= target.frameHeight && area.left < area.right && area.top < area.bottom) {
        "The color area must be a nonempty rectangle inside its reference frame"
    }
    require(target.threshold in AdvancedColorTarget.MIN_THRESHOLD..AdvancedColorTarget.MAX_THRESHOLD) {
        "A color threshold must be between ${AdvancedColorTarget.MIN_THRESHOLD} and ${AdvancedColorTarget.MAX_THRESHOLD}"
    }
}

/** Exact reference-frame pixels; right and bottom are exclusive, as in Android's Rect. */
data class AdvancedScreenRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/**
 * The image is a crop from [captureArea] in a frame of the recorded dimensions.
 * A null [searchArea] searches the whole frame. Coordinates are retained exactly, without scaling.
 */
data class AdvancedImageGeometry(
    val frameWidth: Int,
    val frameHeight: Int,
    val captureArea: AdvancedScreenRect,
    val searchArea: AdvancedScreenRect? = null,
)

/** Pixel decoding also checks the crop dimensions in the host capture/detection boundary. */
fun validateAdvancedImageGeometry(geometry: AdvancedImageGeometry) {
    require(geometry.frameWidth > 0 && geometry.frameHeight > 0) {
        "Image reference frame dimensions must be positive"
    }
    fun validateArea(area: AdvancedScreenRect, label: String) {
        require(area.left >= 0 && area.top >= 0 && area.right <= geometry.frameWidth &&
            area.bottom <= geometry.frameHeight && area.left < area.right && area.top < area.bottom) {
            "The image $label must be a nonempty rectangle inside its reference frame"
        }
    }
    validateArea(geometry.captureArea, "capture area")
    geometry.searchArea?.let { search ->
        validateArea(search, "search area")
        require(search.width >= geometry.captureArea.width && search.height >= geometry.captureArea.height) {
            "The image search area must be large enough to contain the captured image"
        }
    }
}

data class AdvancedSettingDeclaration(
    val key: String,
    val name: String,
    val defaultValue: AdvancedSettingValue,
)

sealed interface AdvancedSettingValue {
    data class BooleanValue(val value: Boolean) : AdvancedSettingValue
    data class IntegerValue(val value: Long) : AdvancedSettingValue
    data class DecimalValue(val value: Double) : AdvancedSettingValue
    data class TextValue(val value: String) : AdvancedSettingValue
}

data class AdvancedMacroSummary(
    val id: String,
    val name: String,
    val revision: Long,
    val lastStartTimestamp: Long = 0,
    val startCount: Long = 0,
)

/** Detached loaded content; changing its byte arrays or collections cannot modify stored content. */
data class AdvancedMacroDocument(
    val id: String,
    val revision: Long,
    val draft: AdvancedMacroDraft,
    val chosenValues: Map<String, AdvancedSettingValue>,
) {
    fun settingValues(): Map<String, AdvancedSettingValue> = draft.settings.associate { declaration ->
        declaration.key to (
            chosenValues[declaration.key]?.takeIf { it.matchesTypeOf(declaration.defaultValue) }
                ?: declaration.defaultValue
            )
    }
}

internal fun AdvancedSettingValue.matchesTypeOf(other: AdvancedSettingValue): Boolean =
    this::class == other::class

/** Ordinary persistence/validation failures belong to the macro UI, not the crash-reporting path. */
class AdvancedMacroStorageException(message: String, cause: Throwable? = null) : Exception(message, cause)

class AdvancedMacroRevisionConflictException(val expected: Long, val actual: Long) :
    Exception("The macro changed since it was loaded (expected revision $expected, found $actual)")

class AdvancedMacroEditorOpenException : Exception("Close this macro's phone editor before synchronizing")
