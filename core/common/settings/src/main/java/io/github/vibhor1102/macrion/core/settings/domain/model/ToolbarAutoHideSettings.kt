/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.settings.domain.model

data class ToolbarAutoHideSettings(
    val enabled: Boolean = false,
    val delaySeconds: Int = 60,
)
