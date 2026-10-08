/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.storage.AdvancedColorTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedColorTarget
import java.util.Locale

/** Internal target-default proof; the key and exact reference display stay fixed. */
@Composable
internal fun ColorTargetProofDialog(
    target: AdvancedColorTarget,
    busy: Boolean,
    error: String?,
    onSave: (AdvancedColorTarget) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable(target.id) { mutableStateOf(target.name) }
    var rgb by rememberSaveable(target.id) { mutableStateOf(String.format(Locale.ROOT, "%06X", target.rgb)) }
    var threshold by rememberSaveable(target.id) { mutableStateOf(target.threshold.toString()) }
    var left by rememberSaveable(target.id) { mutableStateOf(target.area.left.toString()) }
    var top by rememberSaveable(target.id) { mutableStateOf(target.area.top.toString()) }
    var right by rememberSaveable(target.id) { mutableStateOf(target.area.right.toString()) }
    var bottom by rememberSaveable(target.id) { mutableStateOf(target.area.bottom.toString()) }
    val parsedRgb = rgb.trim().takeIf { it.matches(Regex("[0-9A-Fa-f]{6}")) }?.toIntOrNull(16)
    val parsedThreshold = threshold.trim().toIntOrNull()
    val bounds = listOf(left, top, right, bottom).map { it.trim().toIntOrNull() }
    val edited = if (parsedRgb != null && parsedThreshold != null && bounds.all { it != null }) {
        target.copy(name = name.trim(), rgb = parsedRgb, threshold = parsedThreshold,
            area = AdvancedScreenRect(bounds[0]!!, bounds[1]!!, bounds[2]!!, bounds[3]!!))
            .takeIf { runCatching { validateAdvancedColorTarget(it) }.isSuccess }
    } else null
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.color_saved_proof_edit)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.color_saved_proof_identity, target.id, target.frameWidth, target.frameHeight))
                ColorTargetField(name, { name = it }, R.string.color_saved_proof_name, !busy,
                    isError = name.isBlank() || name.trim().length > 160)
                ColorTargetField(rgb, { rgb = it }, R.string.color_saved_proof_rgb, !busy, isError = parsedRgb == null)
                Text(stringResource(R.string.color_saved_proof_rgb_notice), style = MaterialTheme.typography.bodySmall)
                ColorTargetField(threshold, { threshold = it }, R.string.color_saved_proof_threshold, !busy,
                    isError = parsedThreshold == null || parsedThreshold !in AdvancedColorTarget.MIN_THRESHOLD..AdvancedColorTarget.MAX_THRESHOLD,
                    numeric = true)
                Text(stringResource(R.string.color_saved_proof_threshold_notice), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.color_saved_proof_area_notice), style = MaterialTheme.typography.bodySmall)
                ColorTargetField(left, { left = it }, R.string.color_saved_proof_left, !busy,
                    isError = bounds[0]?.let { it >= 0 && it < target.frameWidth } != true, numeric = true)
                ColorTargetField(top, { top = it }, R.string.color_saved_proof_top, !busy,
                    isError = bounds[1]?.let { it >= 0 && it < target.frameHeight } != true, numeric = true)
                ColorTargetField(right, { right = it }, R.string.color_saved_proof_right, !busy,
                    isError = bounds[2]?.let { it <= target.frameWidth && it > (bounds[0] ?: Int.MAX_VALUE) } != true,
                    numeric = true)
                ColorTargetField(bottom, { bottom = it }, R.string.color_saved_proof_bottom, !busy,
                    isError = bounds[3]?.let { it <= target.frameHeight && it > (bounds[1] ?: Int.MAX_VALUE) } != true,
                    numeric = true)
                Text(stringResource(R.string.saved_macro_proof_target_save_notice), style = MaterialTheme.typography.bodySmall)
                if (edited == null) Text(stringResource(R.string.color_saved_proof_invalid), color = MaterialTheme.colorScheme.error)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && edited != null, onClick = { edited?.let(onSave) }) {
                Text(stringResource(R.string.saved_macro_proof_save_target))
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.source_editor_proof_cancel)) }
        },
    )
}

@Composable
private fun ColorTargetField(
    value: String,
    onChange: (String) -> Unit,
    label: Int,
    enabled: Boolean,
    isError: Boolean = false,
    numeric: Boolean = false,
) {
    OutlinedTextField(value, onChange, label = { Text(stringResource(label)) }, enabled = enabled,
        isError = isError, singleLine = true, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text))
}
