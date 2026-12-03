/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.common.permissions

import android.content.ComponentName
import io.github.vibhor1102.macrion.core.common.permissions.model.Permission
import io.github.vibhor1102.macrion.core.common.permissions.model.PermissionAccessibilityService
import io.github.vibhor1102.macrion.core.common.permissions.model.PermissionOverlay
import io.github.vibhor1102.macrion.core.common.permissions.model.PermissionPostNotification

/** Permissions requested by launchers before handing a scenario to the accessibility service. */
fun scenarioLaunchPermissions(
    serviceComponent: ComponentName,
    isServiceRunning: () -> Boolean,
    requestOptionalNotifications: Boolean = true,
): List<Permission> = buildList {
    add(PermissionOverlay())
    add(PermissionAccessibilityService(serviceComponent, isServiceRunning))
    if (requestOptionalNotifications) add(PermissionPostNotification(optional = true))
}
