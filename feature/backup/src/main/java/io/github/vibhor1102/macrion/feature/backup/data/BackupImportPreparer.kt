package io.github.vibhor1102.macrion.feature.backup.data

import android.content.ContentResolver
import android.net.Uri
import io.github.vibhor1102.macrion.core.database.DATABASE_VERSION
import io.github.vibhor1102.macrion.feature.backup.data.base.*
import io.github.vibhor1102.macrion.feature.backup.data.ext.checkingCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID

@OptIn(ExperimentalSerializationApi::class)
internal class BackupImportPreparer(private val cacheDir: File, private val resolver: ContentResolver) {
    private data class StagedScenario(
        val file: File?,
        val name: String,
        val conditionImageNames: Set<String>,
    )

    suspend fun prepare(uri: Uri): BackupImportPlan {
        val directory = File(cacheDir, "$BACKUP_REVIEW_PREFIX${UUID.randomUUID()}")
        try {
            return withContext(Dispatchers.IO) {
                if (!directory.mkdirs()) throw IOException("Could not create the backup review directory")
                val snapshot = File(directory, "source.zip")
                val input = resolver.openInputStream(uri)
                    ?: throw IOException("The backup provider did not open an input stream")
                input.checkingCancellation(coroutineContext).use { source ->
                    BufferedOutputStream(snapshot.outputStream(), IO_BUFFER_BYTES).use { sink ->
                        source.copyTo(sink, IO_BUFFER_BYTES)
                    }
                }
                val scenarios = linkedMapOf<String, StagedScenario>()
                val archivedImages = mutableSetOf<String>()
                val issues = mutableListOf<ImportIssue>()
                val analyzer = BackupImportAnalyzer()
                val format = detectArchiveFormat(
                    BufferedInputStream(snapshot.inputStream(), IO_BUFFER_BYTES),
                    validateSchemas = false,
                    context = coroutineContext,
                ) { name, entry, json ->
                    when {
                        entry == null -> issues += ImportIssue("", "", ImportIssueKind.FIELD, name)
                        entry.kind == BackupEntryKind.CONDITION_IMAGE -> archivedImages += name.conditionImageName(entry.format)
                        json == null -> Unit
                        entry.kind == BackupEntryKind.MANIFEST -> issues += manifestIssues(json)
                        else -> {
                            val result = analyzer.analyze(json, entry.format, entry.kind == BackupEntryKind.SIMPLE_SCENARIO)
                            issues += result.issues
                            val file = result.json?.let { normalized ->
                                File(directory, "scenario-${scenarios.size}.json").apply {
                                    BufferedOutputStream(outputStream(), IO_BUFFER_BYTES).use {
                                        Json.encodeToStream(normalized, it)
                                    }
                                }
                            }
                            scenarios[name] = StagedScenario(file, result.name, result.conditionImageNames)
                        }
                    }
                }
                val referencedImages = mutableSetOf<String>()
                val reviewedScenarios = scenarios.mapValues { (_, scenario) ->
                    coroutineContext.ensureActive()
                    // Old archives can share a basename across scenario folders. Absence is final,
                    // while restore still compares colliding copies before choosing a shared file.
                    val missing = scenario.conditionImageNames - archivedImages
                    missing.forEach { path -> issues += ImportIssue(scenario.name, "", ImportIssueKind.REFERENCE, path) }
                    scenario.file?.takeIf { missing.isEmpty() }?.also { referencedImages += scenario.conditionImageNames }
                }
                BackupImportPlan(directory, snapshot, format, reviewedScenarios, referencedImages, issues)
            }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { removeBackupStagingDirectory(directory) }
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

private const val IO_BUFFER_BYTES = 64 * 1024
