/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.ui.compose

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.core.ui.R

/** Connected choices retain rounded outer corners and smaller corners between rows. */
enum class EditorChoiceGroupPosition {
    First, Middle, Last, Single;

    companion object {
        fun of(index: Int, count: Int): EditorChoiceGroupPosition = when {
            count == 1 -> Single
            index == 0 -> First
            index == count - 1 -> Last
            else -> Middle
        }
    }
}

/** Shared by Smart choices and Advanced menus. The trailing icon belongs to this surface. */
@Composable
fun EditorChoiceCard(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    @DrawableRes icon: Int? = null,
    enabled: Boolean = true,
    @DrawableRes trailingIcon: Int? = R.drawable.ic_chevron_right,
    groupPosition: EditorChoiceGroupPosition? = null,
) {
    val outer = MaterialTheme.shapes.extraLarge
    val inner = MaterialTheme.shapes.extraSmall
    val shape = when (groupPosition) {
        null -> MaterialTheme.shapes.medium
        EditorChoiceGroupPosition.Single -> outer
        else -> RoundedCornerShape(
            topStart = if (groupPosition == EditorChoiceGroupPosition.First) outer.topStart else inner.topStart,
            topEnd = if (groupPosition == EditorChoiceGroupPosition.First) outer.topEnd else inner.topEnd,
            bottomStart = if (groupPosition == EditorChoiceGroupPosition.Last) outer.bottomStart else inner.bottomStart,
            bottomEnd = if (groupPosition == EditorChoiceGroupPosition.Last) outer.bottomEnd else inner.bottomEnd,
        )
    }
    Card(onClick = onClick, enabled = enabled,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = if (groupPosition == null) 6.dp else 2.dp),
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(16.dp)
            .alpha(if (enabled) 1f else .5f), verticalAlignment = Alignment.CenterVertically) {
            icon?.let { Icon(painterResource(it), null, Modifier.size(32.dp)) }
            Column(Modifier.weight(1f).padding(start = if (icon != null) 16.dp else 0.dp, end = 12.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                description?.takeIf(String::isNotBlank)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            trailingIcon?.let { Icon(painterResource(it), null, Modifier.size(24.dp)) }
        }
    }
}
