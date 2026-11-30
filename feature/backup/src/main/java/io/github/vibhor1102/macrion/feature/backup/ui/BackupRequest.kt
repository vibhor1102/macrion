/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.backup.ui

/** One backup dialog and the selection it owns while Android displays the document picker. */
sealed interface BackupRequest {
    data object Import : BackupRequest

    data class Export(
        val dumbScenarioIds: List<Long>,
        val smartScenarioIds: List<Long>,
    ) : BackupRequest
}
