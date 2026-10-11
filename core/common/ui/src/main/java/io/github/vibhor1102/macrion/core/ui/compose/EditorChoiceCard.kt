/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.ui.compose

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.RectangleShape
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

private val LocalGroupedEditorContent = staticCompositionLocalOf { false }

@Composable
private fun EditorChoiceGroupPosition.shape(): Shape {
    val outer = MaterialTheme.shapes.extraLarge
    val inner = MaterialTheme.shapes.extraSmall
    return if (this == EditorChoiceGroupPosition.Single) outer else RoundedCornerShape(
        topStart = if (this == EditorChoiceGroupPosition.First) outer.topStart else inner.topStart,
        topEnd = if (this == EditorChoiceGroupPosition.First) outer.topEnd else inner.topEnd,
        bottomStart = if (this == EditorChoiceGroupPosition.Last) outer.bottomStart else inner.bottomStart,
        bottomEnd = if (this == EditorChoiceGroupPosition.Last) outer.bottomEnd else inner.bottomEnd,
    )
}

/** Non-interactive containment; each child retains its own input, focus and click behavior. */
@Composable
fun EditorGroupedItem(
    position: EditorChoiceGroupPosition = EditorChoiceGroupPosition.Single,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (LocalGroupedEditorContent.current) {
        content()
        return
    }
    Surface(modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
        shape = position.shape(), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        CompositionLocalProvider(LocalGroupedEditorContent provides true, content = content)
    }
}

/** Related choices or fields, without nested clickable cards or a second scrolling container. */
@Composable
fun <T> EditorChoiceGroup(
    items: List<T>,
    modifier: Modifier = Modifier,
    itemContent: @Composable (T) -> Unit,
) {
    Column(modifier.padding(vertical = 6.dp)) {
        items.forEachIndexed { index, item ->
            EditorGroupedItem(EditorChoiceGroupPosition.of(index, items.size)) { itemContent(item) }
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
    val grouped = LocalGroupedEditorContent.current
    val shape = if (grouped) RectangleShape else groupPosition?.shape() ?: MaterialTheme.shapes.medium
    Card(onClick = onClick, enabled = enabled,
        modifier = if (grouped) modifier.fillMaxWidth() else
            modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = if (groupPosition == null) 6.dp else 2.dp),
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = if (grouped) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerLow)) {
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
