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
package io.github.vibhor1102.macrion.feature.smart.config.ui.condition.screen.brief

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.ui.compose.ColorIndicator
import io.github.vibhor1102.macrion.feature.smart.config.R
import io.github.vibhor1102.macrion.feature.smart.config.ui.common.model.condition.UiScreenCondition
import io.github.vibhor1102.macrion.core.ui.R as UiR

@Composable
internal fun ScreenConditionBriefItem(details: UiScreenCondition, orientation: Int, onClick: () -> Unit) {
    val portrait = orientation == Configuration.ORIENTATION_PORTRAIT
    Box(Modifier.fillMaxSize(), if (portrait) Alignment.BottomCenter else Alignment.CenterStart) {
        ElevatedCard(
            onClick = onClick,
            modifier = if (portrait) Modifier.fillMaxWidth().height(80.dp)
                else Modifier.width(124.dp).fillMaxHeight(),
        ) {
            Box(Modifier.fillMaxSize()) {
                if (portrait) ConditionPortrait(details) else ConditionLandscape(details)
                if (details.haveError) {
                    Box(
                        Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 6.dp)
                            .size(6.dp).background(MaterialTheme.colorScheme.error, CircleShape),
                    )
                }
            }
        }
    }
}

@Composable
private fun ConditionPortrait(details: UiScreenCondition) {
    Row(Modifier.fillMaxSize().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(start = 16.dp, end = 8.dp)) {
            Title(details.name, 1)
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                SubText(details.thresholdText, Modifier.weight(1f))
                StateIcon(details)
                SubText(stringResource(details.shouldBeVisibleTextRes))
            }
        }
        VerticalDivider(Modifier.fillMaxHeight().width(1.dp))
        ConditionIcon(details, Modifier.padding(horizontal = 16.dp))
    }
}

@Composable
private fun ConditionLandscape(details: UiScreenCondition) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 4.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Title(details.name, 2, TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        SubText(details.thresholdText, textAlign = TextAlign.Center)
        Row(verticalAlignment = Alignment.CenterVertically) {
            StateIcon(details)
            SubText(stringResource(details.shouldBeVisibleTextRes))
        }
        Spacer(Modifier.height(8.dp))
        ConditionIcon(details)
    }
}

@Composable
private fun Title(text: String, lines: Int, align: TextAlign? = null) = Text(
    text = text,
    style = MaterialTheme.typography.titleMedium,
    fontWeight = FontWeight.Bold,
    maxLines = lines,
    overflow = TextOverflow.Ellipsis,
    textAlign = align,
)

@Composable
private fun SubText(text: String, modifier: Modifier = Modifier, textAlign: TextAlign? = null) = Text(
    text = text,
    modifier = modifier,
    style = MaterialTheme.typography.bodyMedium,
    fontStyle = FontStyle.Italic,
    maxLines = 2,
    overflow = TextOverflow.Ellipsis,
    textAlign = textAlign,
)

@Composable private fun StateIcon(details: UiScreenCondition) = Icon(
    painter = painterResource(details.shouldBeVisibleIconRes),
    contentDescription = null,
    modifier = Modifier.size(16.dp),
    tint = MaterialTheme.colorScheme.onPrimaryContainer,
)

@Composable internal fun ConditionIcon(details: UiScreenCondition, modifier: Modifier = Modifier) = when (val condition = details.condition) {
    is ScreenCondition.Color -> ColorIndicator(condition.color, modifier.size(32.dp))
    is ScreenCondition.Image -> BriefConditionIcon(details.detectionTypeIconRes, modifier)
    is ScreenCondition.Number -> BriefConditionIcon(UiR.drawable.ic_number_condition, modifier)
    is ScreenCondition.Text -> BriefConditionIcon(UiR.drawable.ic_text_condition, modifier)
}

@Composable private fun BriefConditionIcon(icon: Int, modifier: Modifier) = Icon(
    painter = painterResource(icon),
    contentDescription = null,
    modifier = modifier.size(32.dp),
    tint = MaterialTheme.colorScheme.onPrimaryContainer,
)
