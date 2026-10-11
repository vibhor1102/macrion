/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.navigation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import io.github.vibhor1102.macrion.BuildConfig

/** Connects normal app navigation to the local-only Advanced alpha destination. */
object AdvancedAlphaNavigation {
    const val EXTRA_CREATE_NAME = "advanced.alpha.createName"
    const val EXTRA_MACRO_ID = "advanced.saved.macro.id"
    const val MAX_NAME_LENGTH = 60

    fun isAvailable(context: Context): Boolean = BuildConfig.LOCAL_DIAGNOSTICS &&
        context.packageManager.resolveService(Intent().setComponent(ComponentName(context.packageName, OVERLAY_SERVICE)), 0) != null


}

private const val OVERLAY_SERVICE =
    "io.github.vibhor1102.macrion.advanced.overlay.OverlayMacroProofHostService"
