/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.feature.backup.ui

import androidx.annotation.DrawableRes

data class BackupDialogUiState(
    val isLoading: Boolean = false,
    @field:DrawableRes val iconStatus: Int? = null,
    val fileSelectionText: String? = null,
    val requiresCompatibilityPreparation: Boolean = false,
    val showKlickrOption: Boolean = false,
    val klickrCompatibleChecked: Boolean = false,
    val warnOnExportLoss: Boolean = false,
    val warnOnScreenSize: Boolean = false,
    val textStatusText: String? = null,
    val cancelEnabled: Boolean = true,
    val confirmation: BackupConfirmation? = null,
    val confirmButtonText: String? = null,
)

enum class BackupConfirmation {
    REVIEW_PARTIAL_IMPORT,
    RESTORE_PARTIAL_IMPORT,
    SELECT_EXPORT_DESTINATION,
    CLOSE,
}
