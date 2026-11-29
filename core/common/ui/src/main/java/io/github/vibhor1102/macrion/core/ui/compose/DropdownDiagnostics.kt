/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.core.ui.compose

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics
import io.github.vibhor1102.macrion.core.base.crash.CrashDiagnostics.Event

@Composable
fun RecordDropdownVisibility(expanded: Boolean, component: String) {
    LaunchedEffect(expanded) {
        CrashDiagnostics.record(
            event = if (expanded) Event.DROPDOWN_OPENED else Event.DROPDOWN_CLOSED,
            component = component,
        )
    }
}
