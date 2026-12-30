package io.github.vibhor1102.macrion.feature.backup.data.cas

import android.content.ContentResolver
import android.graphics.Point
import android.net.Uri
import android.util.Log
import io.github.vibhor1102.macrion.core.base.extensions.getInt
import io.github.vibhor1102.macrion.core.base.extensions.getString
import io.github.vibhor1102.macrion.core.base.extensions.safeDelete
import io.github.vibhor1102.macrion.core.database.DATABASE_VERSION
import io.github.vibhor1102.macrion.core.database.entity.CompleteScenario
import io.github.vibhor1102.macrion.core.database.entity.ConditionEntity
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbScenarioWithActions
import io.github.vibhor1102.macrion.feature.backup.data.BACKUP_REVIEW_PREFIX
import io.github.vibhor1102.macrion.feature.backup.data.BackupImportAnalyzer
import io.github.vibhor1102.macrion.feature.backup.data.BackupRestoreCallbacks
import io.github.vibhor1102.macrion.feature.backup.data.BackupRestoreError
import io.github.vibhor1102.macrion.feature.backup.data.ImportIssue
import io.github.vibhor1102.macrion.feature.backup.data.ImportIssueKind
import io.github.vibhor1102.macrion.feature.backup.data.VerifiedBackupScenarios
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveEntry
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupEntryKind
import io.github.vibhor1102.macrion.feature.backup.data.base.MACRION_FORMAT_NAME
import io.github.vibhor1102.macrion.feature.backup.data.base.MalformedBackupArchiveException
import io.github.vibhor1102.macrion.feature.backup.data.base.conditionImageName
import io.github.vibhor1102.macrion.feature.backup.data.base.mergeDetectedFormat
import io.github.vibhor1102.macrion.feature.backup.data.base.resolveContainedFile
import io.github.vibhor1102.macrion.feature.backup.data.dumb.DumbScenarioSerializer
import io.github.vibhor1102.macrion.feature.backup.data.ext.checkingCancellation
import io.github.vibhor1102.macrion.feature.backup.data.removeBackupStagingDirectory
import io.github.vibhor1102.macrion.feature.backup.data.smart.ScenarioSerializer
import io.github.vibhor1102.macrion.feature.backup.data.smart.hasDifferentScreenSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/**
 * Private immutable snapshot created by a single streaming pass over the input ZIP.
 * Preserves the "reviewed bytes == imported bytes" guarantee without writing `source.zip`.
 */
internal data class CasBackupImportPlan(
    val directory: File,
    val format: BackupArchiveFormat,
    val containerVersion: Int,
    val scenarios: Map<String, CasStagedScenario>,
    val stagedAssets: Map<String, File>,
    val localNameByArchivePath: Map<String, String>,
    val localNamesByOriginalName: Map<String, Set<String>>,
    val issues: List<ImportIssue>,
    val bytesExtracted: Long,
    val uniqueAssetsStaged: Int,
    val duplicateAssetsSkipped: Int,
) : Closeable {
    val recoverableCount: Int get() = scenarios.values.count { it.file != null }
    val excludedCount: Int get() = scenarios.values.count { it.file == null }
    val requiresReview: Boolean get() = issues.isNotEmpty()
    override fun close() = removeBackupStagingDirectory(directory)
}

internal data class CasStagedScenario(
    val file: File?,
    val name: String,
    val isSimple: Boolean,
    val archiveFolder: String,
    val conditionImageNames: Set<String>,
)

/**
 * Single-pass streaming importer supporting:
 * - Macrion native container v2 (content-addressed `assets/sha256_<hex>.macrion.png`)
 * - Macrion native container v1 (per-folder `Condition_*.macrion.png`)
 * - Legacy Klick'r archives (per-folder `Condition_*.png` and raw extensionless images)
 *
 * Guarantees:
 * - Single ZIP pass (no `source.zip` copy, no second ZipInputStream scan).
 * - In-flight SHA-256 deduplication and digest integrity verification for v2 assets.
 * - Strict quota bounds (entries, single entry bytes, cumulative extracted bytes).
 * - Format mixing, duplicate entry, and traversal rejections.
 * - Atomic publish + rollback without touching pre-existing shared content-addressed files.
 */
@OptIn(ExperimentalSerializationApi::class)
internal class CasBackupImporter(
    private val cacheDir: File,
    private val resolver: ContentResolver,
    private val appDataDir: File,
    private val conditionImageWrites: ConditionImageWrites,
    private val discardUnreferencedImages: suspend (List<String>) -> Unit,
    private val quota: BackupImportQuota = BackupImportQuota(),
) {
    private val smartSerializer = ScenarioSerializer()
    private val dumbSerializer = DumbScenarioSerializer()

    suspend fun prepare(uri: Uri): CasBackupImportPlan {
        val directory = File(cacheDir, "$BACKUP_REVIEW_PREFIX${UUID.randomUUID()}")
        val assetsDir = File(directory, "assets")
        try {
            return withContext(Dispatchers.IO) {
                if (!assetsDir.mkdirs()) throw IOException("Could not create backup staging directory")
                val input = resolver.openInputStream(uri)
                    ?: throw IOException("The backup provider did not open an input stream")

                var archiveFormat: BackupArchiveFormat? = null
                var containerVersion = 1
                var nativeManifestFound = false
                var scenarioEntryFound = false
                var entryCount = 0
                var totalExtractedBytes = 0L
                var duplicateAssetsSkipped = 0

                val seenEntries = mutableSetOf<String>()
                val analyzer = BackupImportAnalyzer()
                val stagedAssets = linkedMapOf<String, File>()
                val localNameByArchivePath = mutableMapOf<String, String>()
                val localNamesByOriginalName = mutableMapOf<String, MutableSet<String>>()
                val rawScenarios = linkedMapOf<String, CasStagedScenario>()
                val issues = mutableListOf<ImportIssue>()
                val copyBuffer = ByteArray(64 * 1024)

                ZipInputStream(input.checkingCancellation(coroutineContext)).use { zipStream ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val zipEntry = try {
                            zipStream.nextEntry
                        } catch (eof: EOFException) {
                            throw MalformedBackupArchiveException(eof)
                        } catch (zipEx: ZipException) {
                            throw MalformedBackupArchiveException(zipEx)
                        } ?: break

                        entryCount++
                        if (entryCount > quota.maxEntries) {
                            throw BackupQuotaExceededException(
                                "Archive exceeds entry quota (${quota.maxEntries})",
                            )
                        }

                        val name = zipEntry.name
                        if (!seenEntries.add(name)) throw MalformedBackupArchiveException()
                        if (zipEntry.isDirectory) continue

                        val casDigest = extractCasDigestFromArchivePath(name)
                        val entry = if (casDigest != null) {
                            null
                        } else {
                            BackupArchiveEntry.recognize(name)
                        }

                        val entryFormat = if (casDigest != null) BackupArchiveFormat.MACRION_NATIVE else entry?.format
                        archiveFormat = mergeDetectedFormat(archiveFormat, entryFormat)

                        when {
                            casDigest != null -> {
                                val temp = File.createTempFile("cas-", ".tmp", assetsDir)
                                try {
                                    val result = temp.outputStream().use { out ->
                                        copyAndDigestWithQuota(
                                            input = zipStream.checkingCancellation(coroutineContext),
                                            output = out,
                                            entryName = name,
                                            quota = quota,
                                            alreadyExtractedBytes = totalExtractedBytes,
                                            context = coroutineContext,
                                            buffer = copyBuffer,
                                        )
                                    }
                                    totalExtractedBytes += result.bytesCopied
                                    if (result.sha256Hex != casDigest) {
                                        throw MalformedBackupArchiveException(
                                            IllegalStateException("CAS asset digest mismatch for $name"),
                                        )
                                    }
                                    val localName = casLocalFileName(result.sha256Hex, "png")
                                    val target = File(assetsDir, localName)
                                    if (stagedAssets.containsKey(localName) || target.isFile) {
                                        temp.safeDelete()
                                        duplicateAssetsSkipped++
                                    } else {
                                        if (!temp.renameTo(target)) {
                                            throw IOException("Could not finalize staged CAS asset $localName")
                                        }
                                        stagedAssets[localName] = target
                                    }
                                    localNameByArchivePath[name] = localName
                                    localNamesByOriginalName.getOrPut(localName) { mutableSetOf() }.add(localName)
                                } catch (error: Throwable) {
                                    temp.safeDelete()
                                    throw error
                                }
                            }

                            entry == null -> {
                                issues += ImportIssue("", "", ImportIssueKind.FIELD, name)
                            }

                            entry.kind == BackupEntryKind.CONDITION_IMAGE -> {
                                val folder = name.substringBeforeLast('/')
                                val originalName = name.conditionImageName(entry.format)
                                val extension = originalName.substringAfterLast('.', missingDelimiterValue = "")
                                val temp = File.createTempFile("img-", ".tmp", assetsDir)
                                try {
                                    val result = temp.outputStream().use { out ->
                                        copyAndDigestWithQuota(
                                            input = zipStream.checkingCancellation(coroutineContext),
                                            output = out,
                                            entryName = name,
                                            quota = quota,
                                            alreadyExtractedBytes = totalExtractedBytes,
                                            context = coroutineContext,
                                            buffer = copyBuffer,
                                        )
                                    }
                                    totalExtractedBytes += result.bytesCopied
                                    val localName = casLocalFileName(result.sha256Hex, extension)
                                    val target = File(assetsDir, localName)
                                    if (stagedAssets.containsKey(localName) || target.isFile) {
                                        temp.safeDelete()
                                        duplicateAssetsSkipped++
                                    } else {
                                        if (!temp.renameTo(target)) {
                                            throw IOException("Could not finalize staged image $localName")
                                        }
                                        stagedAssets[localName] = target
                                    }
                                    localNameByArchivePath["$folder/$originalName"] = localName
                                    localNamesByOriginalName.getOrPut(originalName) { mutableSetOf() }.add(localName)
                                } catch (error: Throwable) {
                                    temp.safeDelete()
                                    throw error
                                }
                            }

                            else -> {
                                val json = try {
                                    Json.decodeFromStream<JsonObject>(
                                        zipStream.checkingCancellation(coroutineContext),
                                    )
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: RuntimeException) {
                                    throw MalformedBackupArchiveException(error)
                                }

                                if (entry.kind == BackupEntryKind.MANIFEST) {
                                    val cv = json.getInt("containerVersion") ?: 0
                                    val dv = json.getInt("databaseVersion") ?: -1
                                    if (json.getString("format") != MACRION_FORMAT_NAME || cv < 1 || dv < 0) {
                                        throw MalformedBackupArchiveException()
                                    }
                                    if (cv !in 1..CAS_CONTAINER_VERSION) {
                                        issues += ImportIssue("Macrion", "", ImportIssueKind.VERSION, "container $cv")
                                    }
                                    if (dv > DATABASE_VERSION) {
                                        issues += ImportIssue("Macrion", "", ImportIssueKind.VERSION, "schema $dv")
                                    }
                                    (json.keys - setOf("format", "containerVersion", "databaseVersion")).forEach { field ->
                                        issues += ImportIssue("Macrion", "", ImportIssueKind.FIELD, field)
                                    }
                                    containerVersion = cv
                                    nativeManifestFound = true
                                } else {
                                    val declaredFormat = json.getString("format")
                                    if (
                                        (entry.format == BackupArchiveFormat.MACRION_NATIVE && declaredFormat != MACRION_FORMAT_NAME) ||
                                        (entry.format == BackupArchiveFormat.KLICKR_COMPATIBLE && declaredFormat == MACRION_FORMAT_NAME)
                                    ) {
                                        throw MalformedBackupArchiveException()
                                    }
                                    scenarioEntryFound = true
                                    val isSimple = entry.kind == BackupEntryKind.SIMPLE_SCENARIO
                                    val result = analyzer.analyze(json, entry.format, isSimple)
                                    issues += result.issues
                                    val file = result.json?.let { normalized ->
                                        File(directory, "scenario-${rawScenarios.size}.json").apply {
                                            outputStream().buffered(64 * 1024).use {
                                                Json.encodeToStream(normalized, it)
                                            }
                                        }
                                    }
                                    rawScenarios[name] = CasStagedScenario(
                                        file = file,
                                        name = result.name,
                                        isSimple = isSimple,
                                        archiveFolder = name.substringBeforeLast('/'),
                                        conditionImageNames = result.conditionImageNames,
                                    )
                                }
                            }
                        }
                    }
                }

                val detectedFormat = archiveFormat ?: throw MalformedBackupArchiveException()
                if (!scenarioEntryFound ||
                    (detectedFormat == BackupArchiveFormat.MACRION_NATIVE && !nativeManifestFound)
                ) {
                    throw MalformedBackupArchiveException()
                }

                // Resolve image references after the single streaming pass regardless of ZIP entry order.
                val resolvedScenarios = rawScenarios.mapValues { (_, scenario) ->
                    val missing = scenario.conditionImageNames.filter { refName ->
                        resolveStagedLocalName(
                            archiveFolder = scenario.archiveFolder,
                            refName = refName,
                            localNameByArchivePath = localNameByArchivePath,
                            localNamesByOriginalName = localNamesByOriginalName,
                            stagedAssets = stagedAssets,
                        ) == null
                    }
                    missing.forEach { refName ->
                        issues += ImportIssue(scenario.name, "", ImportIssueKind.REFERENCE, refName)
                    }
                    if (missing.isEmpty()) scenario else scenario.copy(file = null)
                }

                CasBackupImportPlan(
                    directory = directory,
                    format = detectedFormat,
                    containerVersion = containerVersion,
                    scenarios = resolvedScenarios,
                    stagedAssets = stagedAssets,
                    localNameByArchivePath = localNameByArchivePath,
                    localNamesByOriginalName = localNamesByOriginalName,
                    issues = issues,
                    bytesExtracted = totalExtractedBytes,
                    uniqueAssetsStaged = stagedAssets.size,
                    duplicateAssetsSkipped = duplicateAssetsSkipped,
                )
            }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { removeBackupStagingDirectory(directory) }
            throw error
        }
    }

    suspend fun restore(
        prepared: CasBackupImportPlan,
        screenSize: Point,
        callbacks: BackupRestoreCallbacks,
        allowPartial: Boolean = false,
    ) {
        require(!prepared.requiresReview || allowPartial)

        withContext(Dispatchers.IO) {
            var createdImagePaths = emptyList<String>()
            try {
                val simpleScenarios = mutableListOf<DumbScenarioWithActions>()
                val smartScenarios = mutableListOf<CompleteScenario>()
                val referencedLocalNames = linkedSetOf<String>()
                var failureCount = 0
                var compatWarning = false
                var progress = 0
                callbacks.onProgressChanged(progress)

                for ((_, scenario) in prepared.scenarios) {
                    coroutineContext.ensureActive()
                    val file = scenario.file ?: continue
                    if (scenario.isSimple) {
                        val backup = file.inputStream().buffered(64 * 1024).use {
                            dumbSerializer.deserialize(it, BackupArchiveFormat.MACRION_NATIVE)
                        }
                        if (backup == null) {
                            failureCount++
                            continue
                        }
                        val valid = backup.dumbScenario.takeIf { it.dumbActions.isNotEmpty() }
                        if (valid != null) simpleScenarios.add(valid) else failureCount++
                        callbacks.onProgressChanged(++progress)
                    } else {
                        val backup = file.inputStream().buffered(64 * 1024).use {
                            smartSerializer.deserialize(it, BackupArchiveFormat.MACRION_NATIVE)
                        }
                        if (backup == null) {
                            failureCount++
                            continue
                        }
                        val verified = verifySmartScenario(
                            backup.scenario,
                            scenario.archiveFolder,
                            prepared,
                        )
                        if (verified != null) {
                            smartScenarios.add(verified)
                            verified.events.forEach { event ->
                                event.conditions.forEach { cond ->
                                    if (cond.type == ConditionType.ON_IMAGE_DETECTED) {
                                        cond.path?.let { referencedLocalNames.add(it) }
                                    }
                                }
                            }
                            if (!compatWarning) {
                                compatWarning = hasDifferentScreenSize(
                                    currentWidth = screenSize.x,
                                    currentHeight = screenSize.y,
                                    backupWidth = backup.screenWidth,
                                    backupHeight = backup.screenHeight,
                                )
                            }
                        } else {
                            failureCount++
                        }
                        callbacks.onProgressChanged(++progress)
                    }
                }

                callbacks.onVerification()
                coroutineContext.ensureActive()

                conditionImageWrites.withLock {
                    val created = mutableListOf<String>()
                    try {
                        for (localName in referencedLocalNames) {
                            coroutineContext.ensureActive()
                            val stagedFile = prepared.stagedAssets[localName]
                                ?: throw IOException("Staged CAS asset missing: $localName")
                            val destinationFile = resolveContainedFile(appDataDir, localName)
                            if (destinationFile.isFile) {
                                // Content-addressed match: reuse in place, never add to rollback set.
                                continue
                            }
                            created.add(localName)
                            moveOrCopyFile(stagedFile, destinationFile)
                        }
                        createdImagePaths = created
                        coroutineContext.ensureActive()
                        Log.i(TAG, "Publishing ${smartScenarios.size} smart and ${simpleScenarios.size} simple scenarios")
                        callbacks.onVerified(
                            VerifiedBackupScenarios(
                                simpleScenarios = simpleScenarios,
                                smartScenarios = smartScenarios,
                                failureCount = failureCount,
                                compatWarning = compatWarning,
                            ),
                        )
                    } catch (error: Throwable) {
                        // Release createdImagePaths inside finally after exiting conditionImageWrites lock.
                        createdImagePaths = created
                        throw error
                    }
                }
            } catch (malformed: MalformedBackupArchiveException) {
                Log.e(TAG, "Malformed backup archive", malformed)
                callbacks.onError(BackupRestoreError.MALFORMED_ARCHIVE)
            } catch (ioEx: IOException) {
                Log.e(TAG, "IO error restoring CAS backup", ioEx)
                callbacks.onError(
                    if (ioEx is ZipException || ioEx is EOFException) BackupRestoreError.MALFORMED_ARCHIVE
                    else BackupRestoreError.GENERIC,
                )
            } catch (secEx: SecurityException) {
                Log.e(TAG, "Permission denied restoring CAS backup", secEx)
                callbacks.onError(BackupRestoreError.GENERIC)
            } catch (iaEx: IllegalArgumentException) {
                Log.e(TAG, "Invalid CAS backup data", iaEx)
                callbacks.onError(BackupRestoreError.GENERIC)
            } finally {
                // Re-enter Room checks only after exiting conditionImageWrites lock.
                try {
                    if (createdImagePaths.isNotEmpty()) {
                        withContext(NonCancellable) {
                            discardUnreferencedImages(createdImagePaths)
                        }
                    }
                } finally {
                    removeBackupStagingDirectory(prepared.directory)
                }
            }
        }
    }

    private fun verifySmartScenario(
        scenario: CompleteScenario,
        archiveFolder: String,
        prepared: CasBackupImportPlan,
    ): CompleteScenario? {
        val resolvedEvents = scenario.events.map { event ->
            if (event.actions.isEmpty() || event.conditions.isEmpty()) return null
            if (event.event.type == EventType.IMAGE_EVENT &&
                event.conditions.any { !it.isScreenCondition() }
            ) return null
            if (event.event.type == EventType.TRIGGER_EVENT &&
                event.conditions.any { !it.isTriggerCondition() }
            ) return null

            val resolvedConditions = event.conditions.map { condition ->
                if (condition.type != ConditionType.ON_IMAGE_DETECTED) return@map condition
                val refName = condition.path ?: return null
                val localName = resolveStagedLocalName(
                    archiveFolder = archiveFolder,
                    refName = refName,
                    localNameByArchivePath = prepared.localNameByArchivePath,
                    localNamesByOriginalName = prepared.localNamesByOriginalName,
                    stagedAssets = prepared.stagedAssets,
                ) ?: return null
                condition.copy(path = localName)
            }
            event.copy(conditions = resolvedConditions)
        }
        return scenario.copy(events = resolvedEvents)
    }

    private fun resolveStagedLocalName(
        archiveFolder: String,
        refName: String,
        localNameByArchivePath: Map<String, String>,
        localNamesByOriginalName: Map<String, Set<String>>,
        stagedAssets: Map<String, File>,
    ): String? {
        if (refName in stagedAssets) return refName
        localNameByArchivePath["$archiveFolder/$refName"]?.let { return it }
        return localNamesByOriginalName[refName]?.singleOrNull()
    }

    private fun ConditionEntity.isScreenCondition(): Boolean =
        when (type) {
            ConditionType.ON_COLOR_DETECTED,
            ConditionType.ON_IMAGE_DETECTED,
            ConditionType.ON_NUMBER_DETECTED,
            ConditionType.ON_TEXT_DETECTED -> true
            ConditionType.ON_COUNTER_REACHED,
            ConditionType.ON_BROADCAST_RECEIVED,
            ConditionType.ON_TIMER_REACHED -> false
        }

    private fun ConditionEntity.isTriggerCondition(): Boolean =
        when (type) {
            ConditionType.ON_COUNTER_REACHED,
            ConditionType.ON_BROADCAST_RECEIVED,
            ConditionType.ON_TIMER_REACHED -> true
            ConditionType.ON_COLOR_DETECTED,
            ConditionType.ON_IMAGE_DETECTED,
            ConditionType.ON_NUMBER_DETECTED,
            ConditionType.ON_TEXT_DETECTED -> false
        }
}

private const val TAG = "CasBackupImporter"
