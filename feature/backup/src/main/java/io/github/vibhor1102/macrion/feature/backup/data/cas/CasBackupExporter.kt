package io.github.vibhor1102.macrion.feature.backup.data.cas

import android.content.ContentResolver
import android.graphics.Point
import android.net.Uri
import android.util.Log
import io.github.vibhor1102.macrion.core.database.DATABASE_VERSION
import io.github.vibhor1102.macrion.core.database.entity.ConditionType
import io.github.vibhor1102.macrion.core.database.entity.EventType
import io.github.vibhor1102.macrion.feature.backup.data.BACKUP_EXPORT_PREFIX
import io.github.vibhor1102.macrion.feature.backup.data.BackupExportPlan
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import io.github.vibhor1102.macrion.feature.backup.data.base.MACRION_FORMAT_NAME
import io.github.vibhor1102.macrion.feature.backup.data.base.MACRION_MANIFEST_FILE_NAME
import io.github.vibhor1102.macrion.feature.backup.data.base.backupFolderName
import io.github.vibhor1102.macrion.feature.backup.data.base.mapConditionPaths
import io.github.vibhor1102.macrion.feature.backup.data.base.scenarioBackupFileName
import io.github.vibhor1102.macrion.feature.backup.data.dumb.DumbBackupDataSource
import io.github.vibhor1102.macrion.feature.backup.data.ext.checkingCancellation
import io.github.vibhor1102.macrion.feature.backup.data.smart.ScenarioBackup
import io.github.vibhor1102.macrion.feature.backup.data.smart.ScenarioSerializer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Opt-in Macrion native container v2 exporter:
 * - Emits each unique image exactly once under `assets/sha256_<64-hex>.macrion.png`.
 * - Reads each unique local image file in a single streaming pass (no CRC32 pre-pass), using
 *   `ZipEntry.DEFLATED` with `Deflater.NO_COMPRESSION` (level 0) for near-zero CPU cost.
 * - Preserves atomic export semantics by finalizing into cache before publishing to the provider URI.
 */
internal class CasBackupExporter(
    private val appDataDir: File,
    private val cacheDir: File,
    private val contentResolver: ContentResolver,
) {
    private val smartSerializer = ScenarioSerializer()

    internal data class ExportStats(
        val success: Boolean,
        val uniqueAssetsWritten: Int,
        val totalAssetRefs: Int,
        val imageBytesRead: Long,
        val archiveBytes: Long,
    )

    suspend fun write(
        zipFileUri: Uri,
        plan: BackupExportPlan,
        screenSize: Point,
        onProgressChanged: suspend (current: Int, total: Int) -> Unit,
    ): ExportStats = withContext(Dispatchers.IO) {
        var stagedArchive: File? = null
        var uniqueAssetsWritten = 0
        var totalAssetRefs = 0
        var imageBytesRead = 0L

        try {
            val archive = File.createTempFile(BACKUP_EXPORT_PREFIX, ".zip", cacheDir)
            stagedArchive = archive
            val localToDigest = mutableMapOf<String, String>()
            val emittedDigests = mutableSetOf<String>()
            val copyBuffer = ByteArray(64 * 1024)

            ZipOutputStream(archive.outputStream().buffered(64 * 1024)).use { zip ->
                val dumbDataSource = DumbBackupDataSource(appDataDir)
                val totalCount = plan.dumbScenarios.size + plan.smartScenarios.size
                var written = 0
                onProgressChanged(written, totalCount)

                // Manifest declares containerVersion 2.
                zip.putNextEntry(ZipEntry(MACRION_MANIFEST_FILE_NAME))
                zip.write(
                    """{"format":"macrion","containerVersion":$CAS_CONTAINER_VERSION,"databaseVersion":$DATABASE_VERSION}"""
                        .toByteArray(),
                )
                zip.closeEntry()

                for (dumb in plan.dumbScenarios) {
                    dumbDataSource.addScenarioToZipFile(zip, dumb, screenSize, BackupArchiveFormat.MACRION_NATIVE)
                    onProgressChanged(++written, totalCount)
                }

                // Switch to level 0 (store-through DEFLATE) for already-compressed PNGs so each file
                // is read exactly once without a CRC32 pre-pass.
                zip.setLevel(Deflater.NO_COMPRESSION)

                for (scenario in plan.smartScenarios) {
                    coroutineContext.ensureActive()
                    val entryOutput = zip.checkingCancellation(coroutineContext)

                    val rewritten = scenario.mapConditionPaths { localPath ->
                        totalAssetRefs++
                        val existingDigest = localToDigest[localPath]
                        if (existingDigest != null) {
                            return@mapConditionPaths casLocalFileName(existingDigest, "png")
                        }
                        val sourceFile = File(appDataDir, localPath)
                        if (!sourceFile.isFile) {
                            throw IOException("Condition image missing on export: $localPath")
                        }

                        // If already content-addressed locally, skip reading twice and trust filename digest
                        // only after single-pass streaming into the ZIP (verifies integrity on the fly).
                        val knownDigest = extractCasDigestFromLocalName(localPath)
                        if (knownDigest != null && emittedDigests.add(knownDigest)) {
                            zip.putNextEntry(ZipEntry(casArchiveAssetPath(knownDigest)).apply {
                                method = ZipEntry.DEFLATED
                            })
                            val result = sourceFile.inputStream().use { input ->
                                copyAndDigestWithQuota(
                                    input = input,
                                    output = entryOutput,
                                    entryName = localPath,
                                    quota = BackupImportQuota(
                                        maxSingleEntryBytes = Long.MAX_VALUE,
                                        maxTotalExtractedBytes = Long.MAX_VALUE,
                                    ),
                                    alreadyExtractedBytes = 0L,
                                    context = coroutineContext,
                                    buffer = copyBuffer,
                                )
                            }
                            zip.closeEntry()
                            imageBytesRead += result.bytesCopied
                            if (result.sha256Hex != knownDigest) {
                                throw IOException("Local CAS asset corrupt during export: $localPath")
                            }
                            localToDigest[localPath] = knownDigest
                            uniqueAssetsWritten++
                            return@mapConditionPaths casLocalFileName(knownDigest, "png")
                        } else if (knownDigest != null) {
                            localToDigest[localPath] = knownDigest
                            return@mapConditionPaths casLocalFileName(knownDigest, "png")
                        }

                        // Legacy non-CAS local file: hash once to determine canonical archive path.
                        val hashed = sha256File(sourceFile, coroutineContext)
                        imageBytesRead += hashed.bytesCopied
                        localToDigest[localPath] = hashed.sha256Hex
                        if (emittedDigests.add(hashed.sha256Hex)) {
                            zip.putNextEntry(ZipEntry(casArchiveAssetPath(hashed.sha256Hex)).apply {
                                method = ZipEntry.DEFLATED
                            })
                            sourceFile.inputStream().use { input ->
                                var read: Int
                                while (input.read(copyBuffer).also { read = it } != -1) {
                                    coroutineContext.ensureActive()
                                    entryOutput.write(copyBuffer, 0, read)
                                    imageBytesRead += read
                                }
                            }
                            zip.closeEntry()
                            uniqueAssetsWritten++
                        }
                        casLocalFileName(hashed.sha256Hex, "png")
                    }

                    val folder = "${scenario.backupFolderName()}/"
                    val jsonName = scenario.scenarioBackupFileName(BackupArchiveFormat.MACRION_NATIVE)
                    zip.putNextEntry(ZipEntry(folder))
                    zip.closeEntry()
                    zip.putNextEntry(ZipEntry("$folder$jsonName"))
                    val backup = ScenarioBackup(
                        format = MACRION_FORMAT_NAME,
                        scenario = rewritten,
                        screenWidth = screenSize.x,
                        screenHeight = screenSize.y,
                        version = plan.profile?.portableDatabaseVersion ?: DATABASE_VERSION,
                    )
                    smartSerializer.serialize(backup, entryOutput)
                    zip.closeEntry()
                    onProgressChanged(++written, totalCount)
                }
            }

            val archiveBytes = archive.length()
            coroutineContext.ensureActive()
            withContext(NonCancellable) {
                archive.inputStream().use { input ->
                    val output = contentResolver.openOutputStream(zipFileUri, "wt")
                        ?: throw IOException("The backup provider did not open an output stream")
                    output.use { input.copyTo(it, bufferSize = 64 * 1024) }
                }
            }
            coroutineContext.ensureActive()
            ExportStats(
                success = true,
                uniqueAssetsWritten = uniqueAssetsWritten,
                totalAssetRefs = totalAssetRefs,
                imageBytesRead = imageBytesRead,
                archiveBytes = archiveBytes,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: IOException) {
            Log.e(TAG, "Could not write CAS backup archive", error)
            ExportStats(false, uniqueAssetsWritten, totalAssetRefs, imageBytesRead, 0L)
        } catch (error: SecurityException) {
            Log.e(TAG, "Access denied writing CAS backup archive", error)
            ExportStats(false, uniqueAssetsWritten, totalAssetRefs, imageBytesRead, 0L)
        } finally {
            try {
                if (stagedArchive != null && !stagedArchive.delete()) {
                    Log.w(TAG, "Could not delete staged CAS archive")
                }
            } catch (_: SecurityException) {
            }
        }
    }
}

private const val TAG = "CasBackupExporter"
