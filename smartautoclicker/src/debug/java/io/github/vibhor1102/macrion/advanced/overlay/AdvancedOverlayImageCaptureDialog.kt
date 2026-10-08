/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.overlay

import android.view.ViewGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayDialog
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme
import io.github.vibhor1102.macrion.core.ui.compose.OverlayDialogShape
import io.github.vibhor1102.macrion.core.ui.R as UiR

/** Identity first, so no screenshot needs to remain alive while the keyboard is open. */
internal class AdvancedOverlayImageCaptureDialog(
    private val targetNames: Map<String, String>,
    private val onContinue: (String, String) -> Unit,
    private val onCancelled: () -> Unit,
    private val onClose: () -> Unit,
    private val conflictingTargetIds: Set<String> = emptySet(),
    private val colorCapture: Boolean = false,
) : OverlayDialog(UiR.style.AppTheme) {
    private var accepted = false

    override fun onCreateView(): ViewGroup = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        setContent { MacrionTheme {
            val initialKey = if (colorCapture) "captured_color" else "captured"
            val defaultName = stringResource(if (colorCapture) R.string.advanced_color_capture_proof_default_name
                else R.string.advanced_image_capture_proof_default_name)
            var key by remember { mutableStateOf(initialKey) }
            var name by remember { mutableStateOf(targetNames[initialKey] ?: defaultName) }
            var nameEdited by remember { mutableStateOf(false) }
            val conflictingKey = key in conflictingTargetIds
            val validKey = key.matches(Regex("[A-Za-z0-9_-]{1,64}")) && !conflictingKey
            val validName = name.isNotBlank() && name.length <= 160
            Surface(shape = OverlayDialogShape, color = MaterialTheme.colorScheme.surfaceContainerLowest) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(if (colorCapture) R.string.advanced_color_capture_proof_title
                        else R.string.advanced_capture_proof_title), style = MaterialTheme.typography.titleLarge)
                    if (colorCapture) Text(stringResource(R.string.advanced_color_capture_proof_notice),
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(value = key, onValueChange = { value ->
                        key = value
                        if (!nameEdited) name = targetNames[value] ?: defaultName
                    }, label = { Text(stringResource(R.string.advanced_capture_proof_key)) },
                        isError = !validKey, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        supportingText = { Text(stringResource(if (conflictingKey) R.string.advanced_capture_proof_conflicting_key
                            else R.string.advanced_capture_proof_key_hint)) })
                    OutlinedTextField(value = name, onValueChange = { name = it; nameEdited = true },
                        label = { Text(stringResource(R.string.advanced_capture_proof_name)) },
                        isError = !validName, singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (targetNames.containsKey(key)) Text(stringResource(R.string.advanced_capture_proof_replace),
                        style = MaterialTheme.typography.bodySmall)
                    Button(onClick = {
                        if (!accepted && validKey && validName) {
                            accepted = true
                            onContinue(key, name)
                        }
                    }, enabled = !accepted && validKey && validName) {
                        Text(stringResource(R.string.advanced_capture_proof_next))
                    }
                    TextButton(onClick = ::back) { Text(stringResource(R.string.advanced_capture_proof_cancel)) }
                    TextButton(onClick = onClose) { Text(stringResource(R.string.overlay_macro_proof_close)) }
                }
            }
        } }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!accepted) onCancelled()
    }
}
