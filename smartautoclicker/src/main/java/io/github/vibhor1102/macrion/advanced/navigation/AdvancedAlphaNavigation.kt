/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.navigation

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import io.github.vibhor1102.macrion.BuildConfig

/** Connects normal app navigation to the local-only Advanced alpha destination. */
object AdvancedAlphaNavigation {
    const val EXTRA_CREATE_NAME = "advanced.alpha.createName"
    const val MAX_NAME_LENGTH = 60

    fun isAvailable(context: Context): Boolean = libraryIntent(context) != null

    /** A supplied name asks the library to create an independent Advanced macro. */
    fun open(context: Context, createName: String? = null): Boolean {
        val intent = libraryIntent(context) ?: return false
        if (createName != null) {
            if (createName.isBlank() || createName.length > MAX_NAME_LENGTH) return false
            intent.putExtra(EXTRA_CREATE_NAME, createName.trim())
        }
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun libraryIntent(context: Context): Intent? {
        // The alpha activity is absent from public builds. Never reference its class directly.
        if (!BuildConfig.LOCAL_DIAGNOSTICS) return null
        val intent = Intent().setComponent(ComponentName(context.packageName, LIBRARY_ACTIVITY))
        return intent.takeIf { it.resolveActivity(context.packageManager) != null }
    }
}

private const val LIBRARY_ACTIVITY =
    "io.github.vibhor1102.macrion.advanced.library.AdvancedMacroLibraryActivity"
