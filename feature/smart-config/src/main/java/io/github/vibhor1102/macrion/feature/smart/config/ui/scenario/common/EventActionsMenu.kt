package io.github.vibhor1102.macrion.feature.smart.config.ui.scenario.common

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.key
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.core.common.overlays.dialog.OverlayMessageDialog
import io.github.vibhor1102.macrion.core.ui.R as UiR
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.domain.EventListActions

internal class EventFolders(
    val names: List<String>,
    val current: String?,
    val move: (String?) -> Unit,
)

private enum class EventMenuStep { Options, Folders, Duplicate, CopyFailed, ConfirmDelete }

@Composable
internal fun EventActionsMenu(
    actions: EventListActions,
    onEdit: () -> Unit,
    folders: EventFolders?,
    onDismiss: () -> Unit,
) {
    var step by remember(actions) { mutableStateOf(EventMenuStep.Options) }
    val event = actions.event
    when (step) {
        EventMenuStep.Options, EventMenuStep.Folders -> DropdownMenu(
            scrollState = key(step) { rememberScrollState() },
            expanded = true,
            onDismissRequest = onDismiss,
            offset = DpOffset(16.dp, 0.dp),
            shape = MaterialTheme.shapes.large,
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            if (step == EventMenuStep.Folders && folders != null) {
                FolderDestinations(
                    folders = folders,
                    onBack = { step = EventMenuStep.Options },
                    onSelect = { destination ->
                        onDismiss()
                        if (actions.isCurrent()) folders.move(destination)
                    },
                )
                return@DropdownMenu
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.generic_modify)) },
                leadingIcon = { Icon(painterResource(UiR.drawable.ic_write), null) },
                onClick = {
                    onDismiss()
                    if (actions.isCurrent()) onEdit()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.event_duplicate)) },
                leadingIcon = { Icon(painterResource(UiR.drawable.ic_copy), null) },
                onClick = { step = EventMenuStep.Duplicate },
            )
            if (folders != null) DropdownMenuItem(
                text = { Text(stringResource(R.string.folder_move_event)) },
                leadingIcon = { Icon(painterResource(UiR.drawable.ic_folder), null) },
                onClick = { step = EventMenuStep.Folders },
            )
            DropdownMenuItem(
                text = {
                    Text(stringResource(if (event.enabledOnStart) R.string.event_disable_start else R.string.event_enable_start))
                },
                leadingIcon = {
                    Icon(
                        painterResource(if (event.enabledOnStart) UiR.drawable.ic_cancel else UiR.drawable.ic_check),
                        null, Modifier.size(24.dp),
                    )
                },
                onClick = {
                    onDismiss()
                    actions.toggleInitialState()
                },
            )
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.event_delete)) },
                leadingIcon = { Icon(painterResource(UiR.drawable.ic_delete), null) },
                colors = MenuDefaults.itemColors(
                    textColor = MaterialTheme.colorScheme.error,
                    leadingIconColor = MaterialTheme.colorScheme.error,
                ),
                onClick = { step = EventMenuStep.ConfirmDelete },
            )
        }
        EventMenuStep.Duplicate -> LaunchedEffect(actions) {
            if (actions.duplicate() || !actions.isCurrent()) onDismiss()
            else step = EventMenuStep.CopyFailed
        }
        EventMenuStep.CopyFailed -> OverlayMessageDialog(
            title = stringResource(UiR.string.dialog_overlay_title_warning),
            message = stringResource(R.string.message_copy_image_unavailable),
            onConfirm = onDismiss,
            onDismissRequest = onDismiss,
        )
        EventMenuStep.ConfirmDelete -> OverlayMessageDialog(
            title = stringResource(R.string.event_delete),
            message = stringResource(R.string.event_delete_confirm, event.name) +
                if (actions.isReferenced()) "\n\n" + stringResource(R.string.event_delete_references) else "",
            confirmLabel = R.string.event_delete,
            cancelLabel = R.string.generic_cancel,
            onConfirm = {
                onDismiss()
                actions.delete()
            },
            onDismissRequest = onDismiss,
        )
    }
}

@Composable
private fun FolderDestinations(
    folders: EventFolders,
    onBack: () -> Unit,
    onSelect: (String?) -> Unit,
) {
    DropdownMenuItem(
        text = { Text(stringResource(R.string.folder_move_event), style = MaterialTheme.typography.titleSmall) },
        leadingIcon = { Icon(painterResource(UiR.drawable.ic_back), stringResource(R.string.event_menu_options)) },
        onClick = onBack,
    )
    HorizontalDivider()
    for (name in folders.names) {
        if (name == folders.current) continue
        DropdownMenuItem(
            text = { Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            leadingIcon = { Icon(painterResource(UiR.drawable.ic_folder), null) },
            onClick = { onSelect(name) },
        )
    }
    if (folders.current != null) {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.folder_ungrouped_label)) },
            onClick = { onSelect(null) },
        )
    }
}
