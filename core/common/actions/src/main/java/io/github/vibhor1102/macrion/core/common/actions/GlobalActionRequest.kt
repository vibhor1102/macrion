/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.actions

import android.accessibilityservice.AccessibilityService
import android.os.Build

/** Readable code-layer names over Android's shared accessibility global-action mechanism. */
enum class GlobalActionRequest(val key: String, val androidAction: Int, val minimumSdk: Int = 24) {
    BACK("back", AccessibilityService.GLOBAL_ACTION_BACK),
    HOME("home", AccessibilityService.GLOBAL_ACTION_HOME),
    RECENT_APPS("recent_apps", AccessibilityService.GLOBAL_ACTION_RECENTS),
    NOTIFICATIONS("notifications", AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS),
    QUICK_SETTINGS("quick_settings", AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS),
    POWER_DIALOG("power_dialog", AccessibilityService.GLOBAL_ACTION_POWER_DIALOG),
    LOCK_SCREEN("lock_screen", AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN, 28),
    SCREENSHOT("screenshot", AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT, 28);

    fun perform(executor: AndroidActionExecutor): Boolean =
        Build.VERSION.SDK_INT >= minimumSdk && executor.performGlobalAction(androidAction)

    companion object {
        fun fromKey(key: String): GlobalActionRequest = entries.firstOrNull { it.key == key }
            ?: throw IllegalArgumentException("Unsupported system action: $key")
    }
}
