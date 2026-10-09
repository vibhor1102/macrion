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
import io.github.vibhor1102.macrion.advanced.source.AdvancedMacroEditorEntry

/** Connects normal app navigation to the local-only Advanced alpha destination. */
object AdvancedAlphaNavigation {
    const val EXTRA_CREATE_NAME = "advanced.alpha.createName"
    const val EXTRA_MACRO_ID = "advanced.saved.macro.id"
    const val EXTRA_RETURN_AFTER_LOAD = "advanced.alpha.returnAfterLoad"
    const val MAX_NAME_LENGTH = 60

    fun isAvailable(context: Context): Boolean = libraryIntent(context) != null

    /** UUIDs stay in the Advanced store and never pass through the legacy database-ID launch. */
    fun openMacro(context: Context, macroId: String): Boolean {
        val intent = macroIntent(context, macroId) ?: return false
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

    /** The common library waits for an attached overlay before leaving the underlying app. */
    fun macroIntent(context: Context, macroId: String, returnAfterLoad: Boolean = false): Intent? {
        if (!isAvailable(context) || !MACRO_ID.matches(macroId)) return null
        val intent = Intent().setComponent(ComponentName(context.packageName, OVERLAY_ACTIVITY))
            .putExtra(EXTRA_MACRO_ID, macroId)
            .putExtra(AdvancedMacroEditorEntry.EXTRA_AUTHORING, true)
            .putExtra(EXTRA_RETURN_AFTER_LOAD, returnAfterLoad)
        return intent.takeIf { it.resolveActivity(context.packageManager) != null }
    }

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
private const val OVERLAY_ACTIVITY =
    "io.github.vibhor1102.macrion.advanced.overlay.GeneralMacroOverlayActivity"
private val MACRO_ID = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
