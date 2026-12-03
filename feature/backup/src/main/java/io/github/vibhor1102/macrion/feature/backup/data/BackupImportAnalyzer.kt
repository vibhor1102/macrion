/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.feature.backup.data

import io.github.vibhor1102.macrion.core.database.DATABASE_VERSION
import io.github.vibhor1102.macrion.core.dumb.data.database.DUMB_DATABASE_VERSION
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import io.github.vibhor1102.macrion.feature.backup.data.dumb.normalizeSimpleBackup
import io.github.vibhor1102.macrion.feature.backup.data.smart.normalizeSmartBackup
import kotlinx.serialization.json.JsonObject

internal data class NormalizedBackupContent(
    val json: JsonObject,
    val conditionImageNames: Set<String> = emptySet(),
)

/** Inspection never inserts data. Any loss or unknown version requires a separate user decision. */
internal class BackupImportAnalyzer {
    fun analyze(source: JsonObject, format: BackupArchiveFormat, dumb: Boolean): NormalizedScenario {
        val scenarioKey = if (dumb) "dumbScenario" else "scenario"
        val scenarioName = runCatching { source.obj(scenarioKey).obj("scenario").text("name") }.getOrDefault("?")
        val audit = BackupScenarioAudit(scenarioName)
        val output = try {
            val version = source.long("version").also { require(it > 0 && it <= Int.MAX_VALUE) }.toInt()
            val known = if (format == BackupArchiveFormat.MACRION_NATIVE) {
                if (dumb) version in 1..DUMB_DATABASE_VERSION else version in 8..DATABASE_VERSION
            } else if (dumb) version in setOf(1, 2, 3) else version in 8..25
            if (!known) {
                val product = if (format == BackupArchiveFormat.MACRION_NATIVE) "Macrion" else "Klick’r"
                audit.issue("", ImportIssueKind.VERSION, "$product: $version")
            }

            val rootKeys = setOf("format", "version", "screenWidth", "screenHeight", scenarioKey)
            audit.fields(source, rootKeys, "", ImportIssueKind.FIELD)

            if (dumb) {
                audit.normalizeSimpleBackup(source, format, version)?.let { NormalizedBackupContent(it) }
            } else {
                audit.normalizeSmartBackup(source, format, version)
            }
        } catch (error: IllegalArgumentException) {
            audit.issue("", ImportIssueKind.SCENARIO, error.message.orEmpty().take(160))
            null
        } catch (error: NoSuchElementException) {
            audit.issue("", ImportIssueKind.SCENARIO, error.message.orEmpty().take(160))
            null
        }
        return audit.result(output)
    }
}
