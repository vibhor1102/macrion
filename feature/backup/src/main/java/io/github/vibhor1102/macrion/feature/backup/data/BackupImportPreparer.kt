/* Copyright (C) 2026 Vibhor Goel */
package io.github.vibhor1102.macrion.feature.backup.data

import android.content.ContentResolver
import android.net.Uri
import io.github.vibhor1102.macrion.core.database.DATABASE_VERSION
import io.github.vibhor1102.macrion.feature.backup.data.base.*
import io.github.vibhor1102.macrion.feature.backup.data.ext.checkingCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*
import java.io.File
import java.util.UUID

@OptIn(ExperimentalSerializationApi::class)
internal class BackupImportPreparer(private val cacheDir: File, private val resolver: ContentResolver) {
    suspend fun prepare(uri: Uri): BackupImportPlan {
        val directory = File(cacheDir, "$BACKUP_REVIEW_PREFIX${UUID.randomUUID()}")
        try {
            return withContext(Dispatchers.IO) {
                check(directory.mkdirs())
                val snapshot = File(directory, "source.zip")
                val input = resolver.openInputStream(uri) ?: throw MalformedBackupArchiveException()
                input.checkingCancellation(coroutineContext).use { source ->
                    snapshot.outputStream().use { source.copyTo(it) }
                }
                val scenarios = linkedMapOf<String, File?>()
                val issues = mutableListOf<ImportIssue>()
                val analyzer = BackupImportAnalyzer()
                val format = detectArchiveFormat(
                    snapshot.inputStream(),
                    validateSchemas = false,
                    context = coroutineContext,
                ) { name, entry, json ->
                    when {
                        entry == null -> issues += ImportIssue("", "", ImportIssueKind.FIELD, name)
                        json == null -> Unit
                        entry.kind == BackupEntryKind.MANIFEST -> issues += manifestIssues(json)
                        else -> {
                            val result = analyzer.analyze(json, entry.format, entry.kind == BackupEntryKind.SIMPLE_SCENARIO)
                            issues += result.issues
                            scenarios[name] = result.json?.let { normalized ->
                                File(directory, "scenario-${scenarios.size}.json").apply {
                                    outputStream().use { Json.encodeToStream(normalized, it) }
                                }
                            }
                        }
                    }
                }
                BackupImportPlan(directory, snapshot, format, scenarios, issues)
            }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { directory.deleteRecursively() }
            throw error
        }
    }
}

private fun manifestIssues(manifest: JsonObject): List<ImportIssue> = buildList {
    val containerVersion = manifest.getValue("containerVersion").jsonPrimitive
    val databaseVersion = manifest.getValue("databaseVersion").jsonPrimitive
    if (containerVersion.int != 1) {
        add(ImportIssue("Macrion", "", ImportIssueKind.VERSION, "container $containerVersion"))
    }
    if (databaseVersion.int > DATABASE_VERSION) {
        add(ImportIssue("Macrion", "", ImportIssueKind.VERSION, "schema $databaseVersion"))
    }
    (manifest.keys - setOf("format", "containerVersion", "databaseVersion")).forEach { field ->
        add(ImportIssue("Macrion", "", ImportIssueKind.FIELD, field))
    }
}
