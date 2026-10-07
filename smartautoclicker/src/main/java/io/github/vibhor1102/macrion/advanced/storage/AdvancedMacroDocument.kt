/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

/** Authored content. Source is retained even when it is not currently valid Python. */
data class AdvancedMacroDraft(
    val name: String,
    val source: String,
    val imageTargets: List<AdvancedImageTarget> = emptyList(),
    val settings: List<AdvancedSettingDeclaration> = emptyList(),
)

/** Image bytes belong to this macro, rather than a shared or externally referenced file. */
data class AdvancedImageTarget(
    val id: String,
    val name: String,
    val encodedImage: ByteArray,
    val threshold: Int = DEFAULT_THRESHOLD,
) {
    companion object {
        const val DEFAULT_THRESHOLD = 5
        const val MIN_THRESHOLD = 1
        const val MAX_THRESHOLD = 20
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

data class AdvancedMacroSummary(val id: String, val name: String, val revision: Long)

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
