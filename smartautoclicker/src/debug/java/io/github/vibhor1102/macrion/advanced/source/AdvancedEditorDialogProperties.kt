/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.source

import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.window.DialogProperties

/** Nested dialogs must use the host's window type before Android attaches their windows. */
internal val LocalAdvancedEditorDialogWindowType = staticCompositionLocalOf {
    WindowManager.LayoutParams.TYPE_APPLICATION
}

/** Activity authoring retains normal dialogs; floating authoring supplies its overlay type. */
@Composable
internal fun advancedEditorDialogProperties(): DialogProperties = DialogProperties(
    windowType = LocalAdvancedEditorDialogWindowType.current,
)
