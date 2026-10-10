/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.ui.compose

import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.material3.ElevatedCard
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Shared carousel card geometry; content adapters retain their mode-specific descriptions. */
@Composable
fun BriefItemCard(orientation: Int, onClick: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val portrait = orientation == Configuration.ORIENTATION_PORTRAIT
    Box(Modifier.fillMaxSize(), if (portrait) Alignment.BottomCenter else Alignment.CenterStart) {
        ElevatedCard(onClick = onClick,
            modifier = if (portrait) Modifier.fillMaxWidth().height(80.dp) else Modifier.fillMaxWidth().fillMaxHeight(),
            content = content)
    }
}
