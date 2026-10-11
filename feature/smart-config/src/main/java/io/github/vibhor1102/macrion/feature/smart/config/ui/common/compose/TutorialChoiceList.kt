/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.feature.smart.config.ui.common.compose

import io.github.vibhor1102.macrion.core.ui.compose.OverlayDialogShape
import io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceCard
import io.github.vibhor1102.macrion.core.ui.compose.EditorChoiceGroupPosition

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.core.common.overlays.dialog.implementation.DialogChoice
import io.github.vibhor1102.macrion.core.common.tutorial.domain.model.monitoring.MonitoredViewType
import io.github.vibhor1102.macrion.feature.smart.config.R

@Composable
fun <T : DialogChoice> TutorialChoiceList(
    @StringRes title: Int,
    choices: List<T>,
    onDismiss: () -> Unit,
    onChoiceSelected: (T) -> Unit,
    monitoredType: ((T) -> MonitoredViewType?)? = null,
) {
    Surface(
            shape = OverlayDialogShape,
            modifier = Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerLowest) {
        Column {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onDismiss) { Icon(painterResource(R.drawable.ic_cancel), null) }
                Text(stringResource(title), Modifier.weight(1f).padding(8.dp), style = MaterialTheme.typography.titleLarge)
            }
            LazyColumn(contentPadding = PaddingValues(bottom = 12.dp)) {
                itemsIndexed(choices, key = { _, choice -> choice::class.qualifiedName.orEmpty() }) { index, choice ->
                    val type = monitoredType?.invoke(choice)
                    EditorChoiceCard(
                        title = stringResource(choice.title),
                        description = choice.description?.let { stringResource(it) },
                        icon = choice.iconId,
                        enabled = choice.enabled,
                        groupPosition = EditorChoiceGroupPosition.of(index, choices.size),
                        trailingIcon = if (choice.enabled) R.drawable.ic_chevron_right else choice.disabledIconId,
                        onClick = { onChoiceSelected(choice) },
                        modifier = if (type != null) Modifier.tutorialAnchor(
                            type = type, onClick = { onChoiceSelected(choice) }, enabled = choice.enabled,
                        ) else Modifier,
                    )
                }
            }
        }
    }
}
