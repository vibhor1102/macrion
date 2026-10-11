/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.number

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.github.vibhor1102.macrion.core.domain.model.condition.NumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.condition.*
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.counter.*

/** Stateless fields shared by Smart conditions and Advanced's owned number targets. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NumberFormatField(value: NumberFormatType, onChange: (NumberFormatType) -> Unit, modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(expanded) {
        io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics.record(
            if (expanded) io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics.Event.DROPDOWN_OPENED
            else io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics.Event.DROPDOWN_CLOSED,
            "NumberFormatField",
        )
    }
    ExposedDropdownMenuBox(expanded, { expanded = it }, modifier) {
        OutlinedTextField(stringResource(value.toDropdownItem().title), {}, readOnly = true,
            label = { Text(stringResource(R.string.field_number_condition_number_format_label)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable).fillMaxWidth())
        ExposedDropdownMenu(expanded, { expanded = false }) {
            allNumberFormatDropdownItems().forEach { item ->
                DropdownMenuItem(text = {
                    Column {
                        Text(stringResource(item.title))
                        item.helperText?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }, onClick = { onChange(item.toNumberFormatType()); expanded = false })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NumberComparisonField(value: ComparisonOperation, onChange: (ComparisonOperation) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded, { expanded = it }, modifier) {
        OutlinedTextField(stringResource(value.toCounterOperatorDropdownItem().title), {}, readOnly = true,
            label = { Text(stringResource(R.string.dropdown_comparison_operator_label)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable).fillMaxWidth())
        ExposedDropdownMenu(expanded, { expanded = false }) {
            allCounterComparisonOperatorDropdownItems().forEach { item ->
                DropdownMenuItem(text = { Text(stringResource(item.title)) },
                    onClick = { onChange(item.toComparisonOperation()); expanded = false })
            }
        }
    }
}
