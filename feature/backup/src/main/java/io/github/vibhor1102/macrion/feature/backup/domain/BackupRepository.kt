/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.backup.domain

import android.content.Context
import android.graphics.Point
import android.net.Uri
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import io.github.vibhor1102.macrion.feature.backup.data.BackupArchiveRestorer
import io.github.vibhor1102.macrion.feature.backup.data.BackupArchiveWriter
import io.github.vibhor1102.macrion.feature.backup.data.BackupDownloadsDestination
import io.github.vibhor1102.macrion.feature.backup.data.DownloadsExportResult

import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbDatabase
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.feature.backup.data.BackupExportPlan
import io.github.vibhor1102.macrion.feature.backup.data.BackupImportPlan
import io.github.vibhor1102.macrion.feature.backup.data.BackupImportPreparer
import io.github.vibhor1102.macrion.feature.backup.data.BackupRestoreCallbacks
import io.github.vibhor1102.macrion.feature.backup.data.BackupRestoreError
import io.github.vibhor1102.macrion.feature.backup.data.KlickrCompatibilityProjector
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import io.github.vibhor1102.macrion.feature.backup.data.cas.CasBackupExporter
import io.github.vibhor1102.macrion.feature.backup.data.cas.CasBackupImportPlan
import io.github.vibhor1102.macrion.feature.backup.data.cas.CasBackupImporter
import io.github.vibhor1102.macrion.feature.backup.data.cas.CasExportPolicy
import io.github.vibhor1102.macrion.feature.backup.data.cas.shouldUseCasV2Export
import io.github.vibhor1102.macrion.feature.backup.data.smart.exportedConditionImagePaths
import dagger.hilt.android.qualifiers.ApplicationContext

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

internal typealias PreparedBackupExport = ConditionImageWrites.Retained<BackupExportPlan>

@Singleton
class BackupRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val dumbDatabase: DumbDatabase,
    private val dumbRepository: IDumbRepository,
    private val smartDatabase: ClickDatabase,
    private val smartRepository: IRepository,
    private val conditionImageWrites: ConditionImageWrites,
    @Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
) {

    private val archiveRestorer: BackupArchiveRestorer = BackupArchiveRestorer(
        appDataDir = context.filesDir,
        conditionImageWrites = conditionImageWrites,
        discardUnreferencedImages = smartRepository::discardUnreferencedConditionImages,
    )

    private val archiveWriter = BackupArchiveWriter(context.filesDir, context.cacheDir, context.contentResolver)
    private val casExporter = CasBackupExporter(context.filesDir, context.cacheDir, context.contentResolver)
    private val casImporter = CasBackupImporter(
        cacheDir = context.cacheDir,
        resolver = context.contentResolver,
        appDataDir = context.filesDir,
        conditionImageWrites = conditionImageWrites,
        discardUnreferencedImages = smartRepository::discardUnreferencedConditionImages,
    )
    private val downloadsDestination = BackupDownloadsDestination(context.contentResolver)
    private val importPreparer = BackupImportPreparer(context.cacheDir, context.contentResolver)
    private val cleanup = BackupCleanup(context.cacheDir, ioDispatcher, smartRepository::discardUnreferencedConditionImages)

    internal fun isDownloadsExportSupported(): Boolean = downloadsDestination.isSupported

    internal suspend fun prepareScenarioImport(uri: Uri): BackupImportPlan {
        cleanup.awaitInitialCleanup()
        return importPreparer.prepare(uri)
    }

    /** Opt-in single-pass streaming import supporting CAS v2, native v1, and Klick'r archives. */
    internal suspend fun prepareCasScenarioImport(uri: Uri): CasBackupImportPlan {
        cleanup.awaitInitialCleanup()
        return casImporter.prepare(uri)
    }

    internal fun releasePreparedImport(plan: BackupImportPlan): Job = cleanup.releaseImport(plan)

    /**
     * Create a backup of the provided scenario into the provided file.
     *
     * @param zipFileUri the uri of the file to write the backup into. Must be retrieved using the DocumentProvider.
     * @param dumbScenarios the dumb scenarios to backup.
     * @param smartScenarios the smart scenarios to backup.
     * @param screenSize the size of this device screen.
     *
     * @return a flow on the backup creation progress.
     */
    fun createNativeScenarioBackup(
        zipFileUri: Uri,
        dumbScenarios: List<Long>,
        smartScenarios: List<Long>,
        screenSize: Point,
    ) = flow {
        val plan = prepareScenarioBackup(dumbScenarios, smartScenarios, klickrCompatible = false)
        try {
            emitAll(createPreparedScenarioBackup(zipFileUri, plan, screenSize))
        } finally {
            releasePreparedExport(plan)
        }
    }

    internal suspend fun prepareScenarioBackup(
        dumbScenarioIds: List<Long>,
        smartScenarioIds: List<Long>,
        klickrCompatible: Boolean,
    ): PreparedBackupExport {
        val dumbScenarios = dumbScenarioIds.map { id ->
            checkNotNull(dumbDatabase.dumbScenarioDao().getScenarioWithActions(id)) {
                "Selected Simple scenario $id is no longer available for export"
            }.toSnapshot()
        }
        return conditionImageWrites.retainForRead(
            paths = { plan -> plan.smartScenarios.asSequence().flatMap { it.exportedConditionImagePaths() }.asIterable() },
        ) {
            withContext(ioDispatcher) {
                val smartScenarios = smartScenarioIds.map { id ->
                    checkNotNull(smartDatabase.scenarioDao().getCompleteScenario(id)) {
                        "Selected Smart scenario $id is no longer available for export"
                    }
                }
                if (klickrCompatible) KlickrCompatibilityProjector.createPlan(dumbScenarios, smartScenarios)
                else BackupExportPlan(dumbScenarios, smartScenarios, BackupArchiveFormat.MACRION_NATIVE)
            }
        }
    }

    internal fun releasePreparedExport(plan: PreparedBackupExport) = cleanup.releaseExport(plan)

    internal fun createPreparedScenarioBackup(
        zipFileUri: Uri,
        prepared: PreparedBackupExport,
        screenSize: Point,
        casExportPolicy: CasExportPolicy = CasExportPolicy.LEGACY_V1_DEFAULT,
    ) = channelFlow {
        val plan = prepared.value
        require(
            plan.format != BackupArchiveFormat.KLICKR_COMPATIBLE || plan.profile != null
        ) { "A Klick'r-compatible export requires an explicit compatibility profile." }
        cleanup.awaitInitialCleanup()
        val written = if (shouldUseCasV2Export(plan, casExportPolicy)) {
            casExporter.write(zipFileUri, plan, screenSize) { current, total ->
                send(Backup.Loading(current, total))
            }.success
        } else {
            archiveWriter.write(zipFileUri, plan, screenSize) { current, total ->
                send(Backup.Loading(current, total))
            }
        }
        if (written) {
            send(Backup.Completed(
                successCount = plan.dumbScenarios.size + plan.smartScenarios.size,
                failureCount = 0,
                compatWarning = false,
                klickrCompatibleExport = plan.format == BackupArchiveFormat.KLICKR_COMPATIBLE,
                omittedComponentCount = plan.omittedComponentCount,
            ))
        } else {
            send(Backup.Error())
        }
    }

    internal fun createNativeScenarioBackupToDownloads(
        fileName: String,
        dumbScenarios: List<Long>,
        smartScenarios: List<Long>,
        screenSize: Point,
    ) = flow {
        val plan = prepareScenarioBackup(dumbScenarios, smartScenarios, klickrCompatible = false)
        try {
            emitAll(createPreparedScenarioBackupToDownloads(fileName, plan, screenSize))
        } finally {
            releasePreparedExport(plan)
        }
    }

    internal fun createPreparedScenarioBackupToDownloads(
        fileName: String,
        prepared: PreparedBackupExport,
        screenSize: Point,
        casExportPolicy: CasExportPolicy = CasExportPolicy.LEGACY_V1_DEFAULT,
    ) = channelFlow {
        val plan = prepared.value
        require(
            plan.format != BackupArchiveFormat.KLICKR_COMPATIBLE || plan.profile != null
        ) { "A Klick'r-compatible export requires an explicit compatibility profile." }
        cleanup.awaitInitialCleanup()
        val useCas = shouldUseCasV2Export(plan, casExportPolicy)
        val result = downloadsDestination.withPendingExport(fileName) { uri ->
            if (useCas) {
                casExporter.write(uri, plan, screenSize) { current, total ->
                    send(Backup.Loading(current, total))
                }.success
            } else {
                archiveWriter.write(uri, plan, screenSize) { current, total ->
                    send(Backup.Loading(current, total))
                }
            }
        }
        when (result) {
            is DownloadsExportResult.Saved -> send(Backup.Completed(
                successCount = plan.dumbScenarios.size + plan.smartScenarios.size,
                failureCount = 0,
                compatWarning = false,
                klickrCompatibleExport = plan.format == BackupArchiveFormat.KLICKR_COMPATIBLE,
                omittedComponentCount = plan.omittedComponentCount,
                savedToDownloadsFileName = result.displayName,
            ))
            DownloadsExportResult.Unsupported,
            DownloadsExportResult.Failed -> send(Backup.Error())
        }
    }

    internal fun restorePreparedCasScenarioBackup(
        plan: CasBackupImportPlan,
        screenSize: Point,
        allowPartial: Boolean = false,
    ) = channelFlow {
        casImporter.restore(
            plan,
            screenSize,
            callbacks = BackupRestoreCallbacks(
                onError = { error ->
                    send(Backup.Error(malformedArchive = error == BackupRestoreError.MALFORMED_ARCHIVE))
                },
                onProgressChanged = { current -> send(Backup.Loading(current)) },
                onVerification = { send(Backup.Verification) },
                onVerified = { verified ->
                    val simpleCopies = verified.simpleScenarios.count { scenario ->
                        insertScenarioCopy(dumbDatabase) { dumbRepository.addDumbScenarioCopy(scenario) }
                    }
                    val smartCopies = verified.smartScenarios.count { scenario ->
                        insertScenarioCopy(smartDatabase) { smartRepository.addScenarioCopy(scenario) }
                    }
                    val successCount = simpleCopies + smartCopies
                    val failedCopies = verified.simpleScenarios.size + verified.smartScenarios.size - successCount
                    send(Backup.Completed(
                        successCount = successCount,
                        failureCount = verified.failureCount + failedCopies,
                        compatWarning = verified.compatWarning,
                    ))
                },
            ),
            allowPartial = allowPartial,
        )
    }

    internal fun restorePreparedScenarioBackup(plan: BackupImportPlan, screenSize: Point, allowPartial: Boolean = false) = channelFlow {
        archiveRestorer.restore(
            plan,
            screenSize,
            callbacks = BackupRestoreCallbacks(
                onError = { error ->
                    send(Backup.Error(malformedArchive = error == BackupRestoreError.MALFORMED_ARCHIVE))
                },
                onProgressChanged = { current -> send(Backup.Loading(current)) },
                onVerification = { send(Backup.Verification) },
                onVerified = { verified ->
                    val simpleCopies = verified.simpleScenarios.count { scenario ->
                        insertScenarioCopy(dumbDatabase) { dumbRepository.addDumbScenarioCopy(scenario) }
                    }
                    val smartCopies = verified.smartScenarios.count { scenario ->
                        insertScenarioCopy(smartDatabase) { smartRepository.addScenarioCopy(scenario) }
                    }
                    val successCount = simpleCopies + smartCopies
                    val failedCopies = verified.simpleScenarios.size + verified.smartScenarios.size - successCount
                    send(Backup.Completed(
                        successCount = successCount,
                        failureCount = verified.failureCount + failedCopies,
                        compatWarning = verified.compatWarning,
                    ))
                },
            ),
            allowPartial = allowPartial,
        )
    }
}

/** A repository may return null after a partial insert; force rollback of that entire scenario. */
private suspend fun insertScenarioCopy(database: RoomDatabase, insert: suspend () -> Long?): Boolean = try {
    database.withTransaction { checkNotNull(insert()) }
    true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}
