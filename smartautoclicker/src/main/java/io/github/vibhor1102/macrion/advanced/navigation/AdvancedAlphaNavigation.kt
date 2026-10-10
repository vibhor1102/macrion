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
        Intent().setComponent(ComponentName(context.packageName, OVERLAY_ACTIVITY)).resolveActivity(context.packageManager) != null

    /** The common library waits for an attached overlay before leaving the underlying app. */
    fun macroIntent(context: Context, macroId: String): Intent? {
        if (!isAvailable(context) || !MACRO_ID.matches(macroId)) return null
        val intent = Intent().setComponent(ComponentName(context.packageName, OVERLAY_ACTIVITY))
            .putExtra(EXTRA_MACRO_ID, macroId)
        return intent.takeIf { it.resolveActivity(context.packageManager) != null }
    }

}

private const val OVERLAY_ACTIVITY =
    "io.github.vibhor1102.macrion.advanced.overlay.GeneralMacroOverlayActivity"
private val MACRO_ID = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
