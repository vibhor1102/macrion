/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.ui.action.intent.extras

internal data class ParsedIntentExtraText(val text: String, val value: Any)

/** Preserve interim numeric text while holding its editable value at zero. */
internal fun parseIntentExtraText(currentValue: Any, proposed: String): ParsedIntentExtraText? {
    val text = if (currentValue is Char) proposed.take(1) else proposed
    val number = if (text.isEmpty() || text == "-") "0" else text
    val value = when (currentValue) {
        is Char -> text.firstOrNull() ?: ' '
        is String -> text
        is Byte -> number.toByteOrNull()
        is Short -> number.toShortOrNull()
        is Int -> number.toIntOrNull()
        is Double -> number.toDoubleOrNull()?.takeIf { it.isFinite() }
        is Float -> {
            val withinRange = number.toDoubleOrNull()?.let { it in -Float.MAX_VALUE..Float.MAX_VALUE } == true
            if (withinRange) number.toFloatOrNull() else null
        }
        else -> null
    } ?: return null

    return ParsedIntentExtraText(text, value)
}
