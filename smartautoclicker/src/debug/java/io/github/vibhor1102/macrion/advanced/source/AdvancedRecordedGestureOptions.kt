/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import org.json.JSONArray

@Composable
internal fun AdvancedRecordedGestureOptions(json: String, fields: AdvancedFormDraftState,
    onApply: (String) -> Unit, onDismiss: () -> Unit, registerBackHandler: ((() -> Unit)?) -> Unit) {
    val initial = remember(json) { JSONArray(json) }
    val durations = (0 until initial.length()).map { index -> fields.state("duration:$index") { initial.getJSONObject(index).getDouble("duration").toString() } }
    val starts = (0 until initial.length()).map { index -> fields.state("start:$index") { initial.getJSONObject(index).getDouble("start").toString() } }
    val valid = durations.indices.all { index ->
        val duration = durations[index].value.toDoubleOrNull()
        val start = starts[index].value.toDoubleOrNull()
        duration != null && start != null && duration.isFinite() && start.isFinite() && duration >= .001 &&
            start >= 0 && kotlin.math.round(duration * 1000) + kotlin.math.round(start * 1000) <= 60_000
    }
    AdvancedStepScaffold(stringResource(R.string.advanced_step_duration), busy = false,
        error = if (!valid) stringResource(R.string.advanced_gesture_invalid_timing) else null,
        onBack = onDismiss, applyEnabled = valid, onApply = {
            val updated = JSONArray(json)
            var changed = false
            durations.indices.forEach { index ->
                val stroke = updated.getJSONObject(index)
                val duration = durations[index].value.toDouble()
                val start = starts[index].value.toDouble()
                changed = changed || duration != stroke.getDouble("duration") || start != stroke.getDouble("start")
                stroke.put("duration", duration).put("start", start)
            }
            onApply(if (changed) updated.toString() else json)
        }, registerBackHandler = registerBackHandler) {
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            durations.indices.forEach { index ->
                if (initial.length() > 1) item { Text(stringResource(R.string.advanced_gesture_touch, index + 1), style = MaterialTheme.typography.titleSmall) }
                item { OutlinedTextField(durations[index].value, { durations[index].value = it },
                    label = { Text(stringResource(R.string.advanced_gesture_duration)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth()) }
                item { OutlinedTextField(starts[index].value, { starts[index].value = it },
                    label = { Text(stringResource(R.string.advanced_gesture_start)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth()) }
            }
        }
    }
}
