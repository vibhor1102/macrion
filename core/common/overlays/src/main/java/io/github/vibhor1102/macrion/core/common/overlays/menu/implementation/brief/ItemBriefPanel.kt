/*
 * Copyright (C) 2024 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.core.common.overlays.menu.implementation.brief

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.vibhor1102.macrion.core.ui.R as UiR

@Composable
internal fun ItemBriefPanel(
    isPortrait: Boolean,
    backgroundInput: @Composable () -> Unit,
    carousel: @Composable (Modifier, PaddingValues) -> Unit,
    controls: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        backgroundInput()
        if (isPortrait) {
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(PORTRAIT_FADE_HEIGHT)
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.3f to Color.Black.copy(alpha = 0.53f),
                            1f to Color.Black,
                        ),
                    ),
            )
            Column(Modifier.fillMaxSize()) {
                Spacer(Modifier.height(112.dp))
                Box(Modifier.weight(1f).fillMaxWidth().padding(bottom = 24.dp)) {
                    carousel(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(80.dp),
                        PaddingValues(horizontal = 32.dp),
                    )
                }
                controls()
            }
        } else {
            Box(
                Modifier.align(Alignment.CenterStart).fillMaxHeight().width(LANDSCAPE_FADE_WIDTH)
                    .background(
                        Brush.horizontalGradient(
                            0f to Color.Black,
                            0.7f to Color.Black.copy(alpha = 0.53f),
                            1f to Color.Transparent,
                        ),
                    ),
            )
            Row(Modifier.fillMaxSize()) {
                controls()
                Box(Modifier.weight(1f).fillMaxHeight().padding(start = 16.dp, end = 156.dp)) {
                    carousel(
                        Modifier.align(Alignment.CenterStart).fillMaxHeight().width(124.dp),
                        PaddingValues(vertical = 64.dp),
                    )
                }
            }
        }
    }
}

@Immutable
data class ItemBriefControlsState(
    val indexText: String = "",
    val canDelete: Boolean = false,
    val canReorder: Boolean = false,
    val canSelectPosition: Boolean = false,
    val canPlay: Boolean = false,
)

@Composable
internal fun ItemBriefControls(
    state: ItemBriefControlsState,
    isDeleteAnimating: Boolean,
    isPortrait: Boolean,
    onDelete: () -> Unit,
    onReorder: () -> Unit,
    onPosition: () -> Unit,
    onPlay: () -> Unit,
) {
    val canDelete = state.canDelete && !isDeleteAnimating
    val canReorder = state.canReorder && !isDeleteAnimating
    val canSelectPosition = state.canSelectPosition && !isDeleteAnimating
    val canPlay = state.canPlay && !isDeleteAnimating
    if (isPortrait) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 32.dp, end = 32.dp, top = 8.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BriefIconButton(UiR.drawable.ic_delete, canDelete, onDelete)
            Spacer(Modifier.width(16.dp))
            BriefIconButton(UiR.drawable.ic_swap_vert, canReorder, onReorder)
            Spacer(Modifier.width(20.dp))
            PositionCard(state, enabled = canSelectPosition, onClick = onPosition, modifier = Modifier.weight(1f).height(48.dp))
            Spacer(Modifier.width(20.dp))
            BriefIconButton(UiR.drawable.ic_play_arrow, canPlay, onPlay)
        }
    } else {
        Column(
            modifier = Modifier.fillMaxHeight().padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            BriefIconButton(UiR.drawable.ic_delete, canDelete, onDelete)
            Spacer(Modifier.height(16.dp))
            BriefIconButton(UiR.drawable.ic_swap_vert, canReorder, onReorder)
            Spacer(Modifier.height(20.dp))
            PositionCard(state, enabled = canSelectPosition, onClick = onPosition, modifier = Modifier.width(48.dp))
            Spacer(Modifier.height(20.dp))
            BriefIconButton(UiR.drawable.ic_play_arrow, canPlay, onPlay)
        }
    }
}

@Composable
private fun BriefIconButton(icon: Int, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalIconButton(onClick = onClick, enabled = enabled) {
        Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(24.dp))
    }
}

@Composable
private fun PositionCard(
    state: ItemBriefControlsState,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    ElevatedCard(onClick = onClick, enabled = enabled, modifier = modifier) {
        val isMultiline = state.indexText.contains('\n')
        Box(
            modifier = if (isMultiline) {
                Modifier.fillMaxWidth().padding(vertical = 8.dp)
            } else {
                Modifier.fillMaxSize()
            },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = state.indexText,
                color = MaterialTheme.colorScheme.onSurface.copy(
                    alpha = if (enabled) 1f else 0.38f,
                ),
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                maxLines = if (isMultiline) 3 else 1,
            )
        }
    }
}

internal val PORTRAIT_FADE_HEIGHT = 180.dp
internal val LANDSCAPE_FADE_WIDTH = 252.dp
