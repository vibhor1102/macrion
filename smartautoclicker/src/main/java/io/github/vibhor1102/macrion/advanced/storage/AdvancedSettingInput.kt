/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.storage

/** Retains the declared value's precision when opening a settings form. */
fun advancedSettingInputText(value: AdvancedSettingValue): String = when (value) {
    is AdvancedSettingValue.BooleanValue -> value.value.toString()
    is AdvancedSettingValue.IntegerValue -> value.value.toString()
    is AdvancedSettingValue.DecimalValue -> value.value.toString()
    is AdvancedSettingValue.TextValue -> value.value
}

/** Invalid or incomplete form input cannot change the declared setting's type. */
fun parseAdvancedSettingInput(defaultValue: AdvancedSettingValue, text: String): AdvancedSettingValue? =
    when (defaultValue) {
        is AdvancedSettingValue.BooleanValue -> when (text.trim()) {
            "true" -> AdvancedSettingValue.BooleanValue(true)
            "false" -> AdvancedSettingValue.BooleanValue(false)
            else -> null
        }
        is AdvancedSettingValue.IntegerValue -> text.trim()
            .takeIf { INTEGER_INPUT.matches(it) }
            ?.toLongOrNull()
            ?.let { AdvancedSettingValue.IntegerValue(it) }
        is AdvancedSettingValue.DecimalValue -> text.trim()
            .takeIf { DECIMAL_INPUT.matches(it) }
            ?.toDoubleOrNull()
            ?.takeIf { it.isFinite() }
            ?.let { AdvancedSettingValue.DecimalValue(it) }
        is AdvancedSettingValue.TextValue -> AdvancedSettingValue.TextValue(text)
    }

/** Validate the whole form first, then return only keys whose saved values would change. */
fun advancedSettingInputChanges(
    declarations: List<AdvancedSettingDeclaration>,
    chosenValues: Map<String, AdvancedSettingValue>,
    inputs: Map<String, String>,
): Map<String, AdvancedSettingValue>? {
    val byKey = declarations.associateBy { it.key }
    val changes = mutableMapOf<String, AdvancedSettingValue>()
    for ((key, text) in inputs) {
        val declaration = byKey[key] ?: return null
        val parsed = parseAdvancedSettingInput(declaration.defaultValue, text) ?: return null
        val current = chosenValues[key]?.takeIf { it.matchesTypeOf(declaration.defaultValue) }
            ?: declaration.defaultValue
        if (parsed != current) changes[key] = parsed
    }
    return changes
}

private val INTEGER_INPUT = Regex("[+-]?[0-9]+")
private val DECIMAL_INPUT = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
