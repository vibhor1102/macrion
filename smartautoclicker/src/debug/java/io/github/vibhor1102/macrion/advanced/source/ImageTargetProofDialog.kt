/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.input.KeyboardType
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageGeometry
import io.github.vibhor1102.macrion.advanced.storage.AdvancedImageTarget
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedImageGeometry

@Composable
internal fun ImageTargetProofDialog(
    target: AdvancedImageTarget,
    busy: Boolean,
    error: String?,
    onSave: (String, String, AdvancedImageGeometry?) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by rememberSaveable { mutableStateOf(target.name) }
    var threshold by rememberSaveable { mutableStateOf(target.threshold.toString()) }
    val geometry = target.geometry
    var useSearchArea by rememberSaveable(target.id) { mutableStateOf(geometry?.searchArea != null) }
    var left by rememberSaveable(target.id) { mutableStateOf((geometry?.searchArea?.left ?: 0).toString()) }
    var top by rememberSaveable(target.id) { mutableStateOf((geometry?.searchArea?.top ?: 0).toString()) }
    var right by rememberSaveable(target.id) {
        mutableStateOf((geometry?.searchArea?.right ?: geometry?.frameWidth ?: 0).toString())
    }
    var bottom by rememberSaveable(target.id) {
        mutableStateOf((geometry?.searchArea?.bottom ?: geometry?.frameHeight ?: 0).toString())
    }
    var localError by rememberSaveable(target.id) { mutableStateOf<String?>(null) }
    val invalidBoundsMessage = stringResource(R.string.image_target_geometry_proof_invalid_integer)
    val invalidGeometryMessage = stringResource(R.string.image_target_geometry_proof_invalid_geometry)
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.saved_macro_proof_edit_target)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.saved_macro_proof_target_id, target.id))
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text(stringResource(R.string.saved_macro_proof_target_name)) },
                    enabled = !busy, singleLine = true,
                )
                OutlinedTextField(
                    value = threshold, onValueChange = { threshold = it },
                    label = { Text(stringResource(R.string.saved_macro_proof_target_threshold)) },
                    enabled = !busy, singleLine = true,
                )
                Text(stringResource(R.string.saved_macro_proof_target_threshold_notice))
                if (geometry == null) {
                    Text(
                        stringResource(R.string.image_target_geometry_proof_legacy),
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    Text(stringResource(
                        R.string.image_target_geometry_proof_dimensions,
                        geometry.frameWidth, geometry.frameHeight,
                        geometry.captureArea.width, geometry.captureArea.height,
                    ))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.image_target_geometry_proof_enabled),
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = useSearchArea,
                            enabled = !busy,
                            onCheckedChange = { useSearchArea = it; localError = null },
                        )
                    }
                    Text(
                        stringResource(R.string.image_target_geometry_proof_notice),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (useSearchArea) {
                        ImageTargetGeometryPixelField(left, R.string.image_target_geometry_proof_left, !busy) {
                            left = it; localError = null
                        }
                        ImageTargetGeometryPixelField(top, R.string.image_target_geometry_proof_top, !busy) {
                            top = it; localError = null
                        }
                        ImageTargetGeometryPixelField(right, R.string.image_target_geometry_proof_right, !busy) {
                            right = it; localError = null
                        }
                        ImageTargetGeometryPixelField(bottom, R.string.image_target_geometry_proof_bottom, !busy) {
                            bottom = it; localError = null
                        }
                    }
                }
                Text(stringResource(R.string.saved_macro_proof_target_save_notice), style = MaterialTheme.typography.bodySmall)
                localError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val editedGeometry = if (geometry != null && useSearchArea) {
                    val bounds = listOf(left, top, right, bottom).map { it.trim().toIntOrNull() }
                    if (bounds.any { it == null }) {
                        localError = invalidBoundsMessage
                        return@TextButton
                    }
                    geometry.copy(searchArea = AdvancedScreenRect(
                        bounds[0]!!, bounds[1]!!, bounds[2]!!, bounds[3]!!,
                    ))
                } else geometry?.copy(searchArea = null)
                try {
                    editedGeometry?.let(::validateAdvancedImageGeometry)
                } catch (_: IllegalArgumentException) {
                    localError = invalidGeometryMessage
                    return@TextButton
                }
                localError = null
                onSave(name, threshold, editedGeometry)
            }, enabled = !busy) {
                Text(stringResource(R.string.saved_macro_proof_save_target))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.source_editor_proof_cancel)) }
        },
    )
}

@Composable
private fun ImageTargetGeometryPixelField(
    value: String,
    label: Int,
    enabled: Boolean,
    onValueChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(stringResource(label)) },
        enabled = enabled,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}
