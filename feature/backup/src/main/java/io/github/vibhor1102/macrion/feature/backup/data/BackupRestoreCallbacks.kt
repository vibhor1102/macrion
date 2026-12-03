/*
 * Copyright (C) 2023 Kevin Buzeau
 * 
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 * 
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 * 
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package io.github.vibhor1102.macrion.feature.backup.data

import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioWithActions

internal data class VerifiedBackupScenarios(
    val simpleScenarios: List<DumbScenarioWithActions>,
    val smartScenarios: List<CompleteScenario>,
    val failureCount: Int,
    val compatWarning: Boolean,
)

internal class BackupRestoreCallbacks(
    val onProgressChanged: suspend (current: Int) -> Unit,
    val onError: suspend (BackupRestoreError) -> Unit,
    /** Receives verified scenarios while the image lock still protects their published files. */
    val onVerified: suspend (VerifiedBackupScenarios) -> Unit,
    val onVerification: suspend () -> Unit = {},
)

internal enum class BackupRestoreError {
    GENERIC,
    MALFORMED_ARCHIVE,
}
