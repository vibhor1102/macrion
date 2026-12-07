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
package io.github.vibhor1102.macrion.feature.dumb.config.ui.brief

import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.vibhor1102.macrion.core.dumb.domain.model.DumbAction
import io.github.vibhor1102.macrion.core.ui.compose.MultiTouchBriefCard
import io.github.vibhor1102.macrion.core.ui.compose.MultiTouchBriefChild
import io.github.vibhor1102.macrion.core.ui.compose.MultiTouchKind
import io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.ActionText
import io.github.vibhor1102.macrion.feature.dumb.config.ui.actions.copy.DumbActionDetails

@Composable
internal fun DumbActionBriefItem(
    details: DumbActionDetails,
    orientation: Int,
    onClick: () -> Unit,
) {
    val portrait = orientation == Configuration.ORIENTATION_PORTRAIT
    val isSplit = details.action is DumbAction.DumbSplitAction

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = if (portrait) Alignment.BottomCenter else Alignment.CenterStart,
    ) {
        if (isSplit) {
            MultiTouchBriefCard(
                name = details.name,
                icon = details.icon,
                children = details.subActionDetails.map { child ->
                    val action = child.action
                    val kind = when (action) {
                        is DumbAction.DumbClick -> MultiTouchKind.TAP
                        is DumbAction.DumbSwipe -> MultiTouchKind.SWIPE
                        else -> MultiTouchKind.OTHER
                    }
                    MultiTouchBriefChild(
                        name = child.name,
                        icon = child.icon,
                        kind = kind,
                        durationMs = when (action) {
                            is DumbAction.DumbClick -> action.pressDurationMs
                            is DumbAction.DumbSwipe -> action.swipeDurationMs
                            else -> null
                        },
                        needsSetup = child.haveError || kind == MultiTouchKind.OTHER,
                    )
                },
                needsSetup = details.haveError,
                portrait = portrait,
                onClick = onClick,
                modifier = if (portrait) Modifier.fillMaxWidth().height(80.dp)
                    else Modifier.fillMaxWidth().fillMaxHeight(),
            )
        } else {
            ElevatedCard(
                onClick = onClick,
                modifier = if (portrait) Modifier.fillMaxWidth().height(80.dp) else Modifier.width(136.dp).fillMaxHeight(),
            ) {
                if (portrait) {
                    Row(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ActionText(details, Modifier.weight(1f).padding(start = 16.dp), Alignment.Start, 1, TextAlign.Start)
                        Icon(
                            painter = painterResource(details.icon),
                            contentDescription = null,
                            modifier = Modifier.padding(end = 4.dp).size(32.dp),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                } else {
                    Box(Modifier.fillMaxSize()) {
                        Column(
                            Modifier.fillMaxSize().padding(horizontal = 4.dp, vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            ActionText(details, Modifier.weight(1f).fillMaxWidth(), Alignment.CenterHorizontally, 2, TextAlign.Center)
                            Spacer(Modifier.height(8.dp))
                            Icon(
                                painter = painterResource(details.icon),
                                contentDescription = null,
                                modifier = Modifier.size(32.dp),
                                tint = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        }

    }
}
