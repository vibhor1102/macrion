/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.backup.data.base

import io.github.vibhor1102.macrion.core.base.FILE_EXTENSION_JSON
import io.github.vibhor1102.macrion.core.bitmaps.CONDITION_FILE_EXTENSION
import io.github.vibhor1102.macrion.core.bitmaps.CONDITION_FILE_PREFIX
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioWithActions


/** Prefix for all Simple scenario folders. */
private const val DUMB_SCENARIO_BACKUP_FILE_PREFIX = "dumb-"

private const val SIMPLE_PATH = "$DUMB_SCENARIO_BACKUP_FILE_PREFIX[0-9]+/[0-9]+"
private const val SMART_PATH = "[0-9]+/[0-9]+"
private const val IMAGE_PATH = "[0-9]+/$CONDITION_FILE_PREFIX-?[0-9]+"

/** Get the ZIP directory for a Simple scenario. */
internal fun DumbScenarioWithActions.backupFolderName(): String =
    "$DUMB_SCENARIO_BACKUP_FILE_PREFIX${scenario.id}"

internal fun DumbScenarioWithActions.scenarioBackupFileName(format: BackupArchiveFormat): String =
    "${scenario.id}$FILE_EXTENSION_JSON".forFormat(format)

/** Get the ZIP directory for a Smart scenario. */
internal fun CompleteScenario.backupFolderName(): String = "${scenario.id}"

internal fun CompleteScenario.scenarioBackupFileName(format: BackupArchiveFormat): String =
    "${scenario.id}$FILE_EXTENSION_JSON".forFormat(format)

internal val dumbScenarioBackupPath = klickrBackupPath(SIMPLE_PATH, FILE_EXTENSION_JSON)
internal val macrionDumbScenarioBackupPath = macrionBackupPath(SIMPLE_PATH, FILE_EXTENSION_JSON)
internal val smartScenarioBackupPath = klickrBackupPath(SMART_PATH, FILE_EXTENSION_JSON)
internal val macrionSmartScenarioBackupPath = macrionBackupPath(SMART_PATH, FILE_EXTENSION_JSON)
internal val conditionBackupPath = klickrBackupPath(IMAGE_PATH, CONDITION_FILE_EXTENSION)
internal val macrionConditionBackupPath = macrionBackupPath(IMAGE_PATH, CONDITION_FILE_EXTENSION)

// Raw-pixel condition files predate PNG and have no image extension.
internal val legacyConditionBackupPath = Regex(IMAGE_PATH)
internal val macrionRawConditionBackupPath = macrionBackupPath(IMAGE_PATH, "")

private fun klickrBackupPath(pathPattern: String, extension: String): Regex =
    Regex(pathPattern + Regex.escape(extension))

private fun macrionBackupPath(pathPattern: String, extension: String): Regex =
    Regex(pathPattern + Regex.escape(".macrion$extension"))

private fun String.forFormat(format: BackupArchiveFormat): String =
    if (format == BackupArchiveFormat.MACRION_NATIVE) withMacrionSubExtension() else this

internal fun CompleteScenario.mapConditionPaths(transform: (String) -> String): CompleteScenario = copy(
    events = events.map { event ->
        event.copy(conditions = event.conditions.map { condition ->
            condition.copy(path = condition.path?.let(transform))
        })
    },
)
