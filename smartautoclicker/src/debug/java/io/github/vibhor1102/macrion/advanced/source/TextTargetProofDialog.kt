/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.graphics.Point
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.advanced.storage.AdvancedScreenRect
import io.github.vibhor1102.macrion.advanced.storage.AdvancedTextTarget
import io.github.vibhor1102.macrion.advanced.storage.validateAdvancedTextTarget
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRAlphabet

/** Internal metadata authoring proof; editing never changes the key or reference display. */
@Composable
internal fun TextTargetProofDialog(
    target: AdvancedTextTarget?,
    dimensions: Point,
    busy: Boolean,
    error: String?,
    onSave: (AdvancedTextTarget) -> Unit,
    onDismiss: () -> Unit,
) {
    var id by rememberSaveable(target?.id) { mutableStateOf(target?.id ?: "named_text") }
    var name by rememberSaveable(target?.id) { mutableStateOf(target?.name.orEmpty()) }
    var text by rememberSaveable(target?.id) { mutableStateOf(target?.text.orEmpty()) }
    var alphabetName by rememberSaveable(target?.id) { mutableStateOf((target?.alphabet ?: OCRAlphabet.LATIN).name) }
    var alphabetMenu by remember { mutableStateOf(false) }
    var similarity by rememberSaveable(target?.id) {
        mutableStateOf((target?.minSimilarity ?: AdvancedTextTarget.DEFAULT_MIN_SIMILARITY).toString())
    }
    var fullFrame by rememberSaveable(target?.id) { mutableStateOf(target?.area == null) }
    var left by rememberSaveable(target?.id) { mutableStateOf((target?.area?.left ?: 0).toString()) }
    var top by rememberSaveable(target?.id) { mutableStateOf((target?.area?.top ?: 0).toString()) }
    var right by rememberSaveable(target?.id) { mutableStateOf((target?.area?.right ?: dimensions.x).toString()) }
    var bottom by rememberSaveable(target?.id) { mutableStateOf((target?.area?.bottom ?: dimensions.y).toString()) }
    val parsedSimilarity = similarity.trim().toIntOrNull()
    val bounds = listOf(left, top, right, bottom).map { it.trim().toIntOrNull() }
    val area = if (!fullFrame && bounds.all { it != null }) {
        AdvancedScreenRect(bounds[0]!!, bounds[1]!!, bounds[2]!!, bounds[3]!!)
    } else null
    val edited = if (parsedSimilarity != null && (fullFrame || area != null)) {
        AdvancedTextTarget(id.trim(), name.trim(), text, dimensions.x, dimensions.y,
            area = area, alphabet = OCRAlphabet.valueOf(alphabetName), minSimilarity = parsedSimilarity)
            .takeIf { runCatching { validateAdvancedTextTarget(it) }.isSuccess }
    } else null

    ProofEditorDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(if (target == null) R.string.text_saved_proof_add else R.string.text_saved_proof_edit)) },
        text = {
            Column(Modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.text_saved_proof_identity, target?.id ?: id.trim(), dimensions.x, dimensions.y))
                if (target == null) {
                    TextTargetField(id, { id = it }, R.string.text_saved_proof_key, !busy,
                        isError = !id.trim().matches(Regex("[A-Za-z0-9_-]{1,64}")))
                    Text(stringResource(R.string.text_saved_proof_key_notice), style = MaterialTheme.typography.bodySmall)
                }
                TextTargetField(name, { name = it }, R.string.text_saved_proof_name, !busy,
                    isError = name.isBlank() || name.trim().length > 160)
                OutlinedTextField(
                    value = text, onValueChange = { text = it },
                    label = { Text(stringResource(R.string.text_saved_proof_text)) },
                    enabled = !busy, modifier = Modifier.fillMaxWidth(), minLines = 2,
                    isError = text.isBlank() || text.length > AdvancedTextTarget.MAX_TEXT_LENGTH || '\u0000' in text,
                )
                Text(stringResource(R.string.text_saved_proof_text_notice), style = MaterialTheme.typography.bodySmall)
                Column {
                    OutlinedButton(onClick = { alphabetMenu = true }, enabled = !busy) {
                        Text(stringResource(R.string.text_saved_proof_alphabet, alphabetName))
                    }
                    if (LocalProofEditorInlineDialogs.current) {
                        if (alphabetMenu && !busy) OCRAlphabet.entries.forEach { alphabet ->
                            TextButton(onClick = { alphabetName = alphabet.name; alphabetMenu = false }) {
                                Text(alphabet.name)
                            }
                        }
                    } else {
                        DropdownMenu(expanded = alphabetMenu && !busy, onDismissRequest = { alphabetMenu = false }) {
                            OCRAlphabet.entries.forEach { alphabet ->
                                DropdownMenuItem(text = { Text(alphabet.name) }, onClick = {
                                    alphabetName = alphabet.name
                                    alphabetMenu = false
                                })
                            }
                        }
                    }
                }
                TextTargetField(similarity, { similarity = it }, R.string.text_saved_proof_similarity, !busy,
                    isError = parsedSimilarity == null || parsedSimilarity !in AdvancedTextTarget.MIN_SIMILARITY..AdvancedTextTarget.MAX_SIMILARITY,
                    numeric = true)
                Text(stringResource(R.string.text_saved_proof_similarity_notice), style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = fullFrame, onCheckedChange = { fullFrame = it }, enabled = !busy)
                    Text(stringResource(R.string.text_saved_proof_full_frame))
                }
                Text(stringResource(R.string.text_saved_proof_area_notice), style = MaterialTheme.typography.bodySmall)
                if (!fullFrame) {
                    TextTargetField(left, { left = it }, R.string.text_saved_proof_left, !busy,
                        isError = bounds[0]?.let { it >= 0 && it < dimensions.x } != true, numeric = true)
                    TextTargetField(top, { top = it }, R.string.text_saved_proof_top, !busy,
                        isError = bounds[1]?.let { it >= 0 && it < dimensions.y } != true, numeric = true)
                    TextTargetField(right, { right = it }, R.string.text_saved_proof_right, !busy,
                        isError = bounds[2]?.let { it <= dimensions.x && it > (bounds[0] ?: Int.MAX_VALUE) } != true,
                        numeric = true)
                    TextTargetField(bottom, { bottom = it }, R.string.text_saved_proof_bottom, !busy,
                        isError = bounds[3]?.let { it <= dimensions.y && it > (bounds[1] ?: Int.MAX_VALUE) } != true,
                        numeric = true)
                }
                Text(stringResource(R.string.saved_macro_proof_target_save_notice), style = MaterialTheme.typography.bodySmall)
                if (edited == null) Text(stringResource(R.string.text_saved_proof_invalid), color = MaterialTheme.colorScheme.error)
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
private fun TextTargetField(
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
