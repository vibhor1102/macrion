/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceCard
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** Literal inputs stay in the action form; expressions retain the common Python value editor. */
@Composable
internal fun AdvancedDeviceActionValue(
    key: String, label: String, value: PythonSourceValue, enabled: Boolean,
    onChange: (PythonSourceValue) -> Unit, onExpression: () -> Unit, onPick: (() -> Unit)? = null,
) {
    val options = when (key) {
        "action" -> if (value is PythonSourceValue.TextLiteral && value.value in listOf("back", "home", "recent_apps"))
            listOf("back" to R.string.advanced_step_system_back, "home" to R.string.advanced_step_system_home,
                "recent_apps" to R.string.advanced_step_system_recents) else emptyList()
        "importance" -> listOf("2" to R.string.advanced_step_importance_low, "3" to R.string.advanced_step_importance_default,
            "4" to R.string.advanced_step_importance_high)
        else -> emptyList()
    }
    if (onPick != null && value is PythonSourceValue.TextLiteral) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { EditorChoiceCard(title = label,
                description = if (key == "uri") value.value.takeIf(String::isNotBlank)?.let { stringResource(R.string.advanced_step_sound_selected) }
                    else value.value.takeIf(String::isNotBlank), enabled = enabled, onClick = onPick) }
            IconButton(onExpression, enabled = enabled) {
                Icon(painterResource(R.drawable.ic_advanced_code), stringResource(R.string.advanced_value_source))
            }
        }
    } else if (options.isNotEmpty() && (value is PythonSourceValue.TextLiteral || value is PythonSourceValue.IntegerLiteral)) {
        var expanded by remember { mutableStateOf(false) }
        val selected = if (value is PythonSourceValue.TextLiteral) value.value else (value as PythonSourceValue.IntegerLiteral).value.toString()
        Box {
            EditorChoiceCard(title = label, description = options.firstOrNull { it.first == selected }?.second?.let { stringResource(it) },
                enabled = enabled, onClick = { expanded = true }, trailingIcon = UiR.drawable.ic_chevron_down)
            DropdownMenu(expanded, { expanded = false }) {
                options.forEach { (code, title) -> DropdownMenuItem(text = { Text(stringResource(title)) }, onClick = {
                    onChange(if (value is PythonSourceValue.TextLiteral) PythonSourceValue.TextLiteral(code)
                        else PythonSourceValue.IntegerLiteral(code.toLong()))
                    expanded = false
                }) }
            }
        }
    } else when (value) {
        is PythonSourceValue.TextLiteral -> OutlinedTextField(
            value = value.value, onValueChange = { onChange(PythonSourceValue.TextLiteral(it.take(64_000))) },
            label = { Text(label) }, enabled = enabled,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            trailingIcon = { IconButton(onExpression, enabled = enabled) {
                Icon(painterResource(R.drawable.ic_advanced_code), stringResource(R.string.advanced_value_source))
            } },
        )
        is PythonSourceValue.BooleanLiteral -> Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, Modifier.weight(1f))
            Switch(value.value, { onChange(PythonSourceValue.BooleanLiteral(it)) }, enabled = enabled)
            IconButton(onExpression, enabled = enabled) {
                Icon(painterResource(R.drawable.ic_advanced_code), stringResource(R.string.advanced_value_source))
            }
        }
        else -> AdvancedStepValueRow(label, advancedValueSummary(value), enabled, onClick = onExpression)
    }
}
