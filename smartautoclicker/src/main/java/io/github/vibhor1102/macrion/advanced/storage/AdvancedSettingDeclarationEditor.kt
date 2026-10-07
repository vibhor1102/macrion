/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

enum class AdvancedSettingType {
    BOOLEAN, INTEGER, DECIMAL, TEXT;

    fun defaultValue(): AdvancedSettingValue = when (this) {
        BOOLEAN -> AdvancedSettingValue.BooleanValue(false)
        INTEGER -> AdvancedSettingValue.IntegerValue(0L)
        DECIMAL -> AdvancedSettingValue.DecimalValue(0.0)
        TEXT -> AdvancedSettingValue.TextValue("")
    }
}

fun advancedSettingType(value: AdvancedSettingValue): AdvancedSettingType = when (value) {
    is AdvancedSettingValue.BooleanValue -> AdvancedSettingType.BOOLEAN
    is AdvancedSettingValue.IntegerValue -> AdvancedSettingType.INTEGER
    is AdvancedSettingValue.DecimalValue -> AdvancedSettingType.DECIMAL
    is AdvancedSettingValue.TextValue -> AdvancedSettingType.TEXT
}

/** Edits retain a stable source key; new declarations are appended after the existing ones. */
fun updateAdvancedSettingDeclarations(
    declarations: List<AdvancedSettingDeclaration>,
    originalKey: String?,
    key: String,
    name: String,
    type: AdvancedSettingType,
    defaultText: String,
): List<AdvancedSettingDeclaration> {
    if (originalKey == null) {
        require(declarations.none { it.key == key }) { "A setting already uses this key" }
    } else {
        require(key == originalKey) { "A setting key cannot be renamed because Python may reference it" }
        require(declarations.any { it.key == originalKey }) { "The setting to edit no longer exists" }
    }
    val defaultValue = requireNotNull(parseAdvancedSettingInput(type.defaultValue(), defaultText)) {
        when (type) {
            AdvancedSettingType.BOOLEAN -> "A toggle default must be true or false"
            AdvancedSettingType.INTEGER -> "Enter a whole-number default within the supported integer range"
            AdvancedSettingType.DECIMAL -> "Enter a finite decimal-number default"
            AdvancedSettingType.TEXT -> "Invalid setting text"
        }
    }
    val edited = AdvancedSettingDeclaration(key, name, defaultValue)
    val updated = if (originalKey == null) declarations + edited
        else declarations.map { if (it.key == originalKey) edited else it }
    AdvancedMacroFormat.validateSettingDeclarations(updated)
    return updated
}

/** Removal affects the declaration list only; source and historical chosen values are separate. */
fun removeAdvancedSettingDeclaration(
    declarations: List<AdvancedSettingDeclaration>,
    key: String,
): List<AdvancedSettingDeclaration> {
    require(declarations.any { it.key == key }) { "The setting to remove no longer exists" }
    return declarations.filterNot { it.key == key }.also(AdvancedMacroFormat::validateSettingDeclarations)
}
