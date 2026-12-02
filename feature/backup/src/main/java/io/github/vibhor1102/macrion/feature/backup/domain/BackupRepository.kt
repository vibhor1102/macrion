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

import io.github.vibhor1102.macrion.core.database.ClickDatabase
import io.github.vibhor1102.macrion.core.domain.ConditionImageWrites
import io.github.vibhor1102.macrion.core.domain.IRepository
import io.github.vibhor1102.macrion.core.dumb.data.database.DumbDatabase
import io.github.vibhor1102.macrion.core.dumb.domain.IDumbRepository
import io.github.vibhor1102.macrion.feature.backup.data.BackupError
import io.github.vibhor1102.macrion.feature.backup.data.BackupExportPlan
import io.github.vibhor1102.macrion.feature.backup.data.BackupImportPlan
import io.github.vibhor1102.macrion.feature.backup.data.BackupImportPreparer
import io.github.vibhor1102.macrion.feature.backup.data.BackupProgress
import io.github.vibhor1102.macrion.feature.backup.data.KlickrCompatibilityProjector
import io.github.vibhor1102.macrion.feature.backup.data.base.BackupArchiveFormat
import io.github.vibhor1102.macrion.feature.backup.data.clearAbandonedBackupCache
import io.github.vibhor1102.macrion.feature.backup.data.smart.exportedConditionImagePaths
import dagger.hilt.android.qualifiers.ApplicationContext

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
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
) {

    private val archiveRestorer: BackupArchiveRestorer = BackupArchiveRestorer(
        appDataDir = context.filesDir,
        conditionImageWrites = conditionImageWrites,
        discardUnreferencedImages = smartRepository::discardUnreferencedConditionImages,
    )

    private val archiveWriter = BackupArchiveWriter(context.filesDir, context.cacheDir, context.contentResolver)
    private val importPreparer = BackupImportPreparer(context.cacheDir, context.contentResolver)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // One cleanup per process, before any operation can create a new cache file.
    private val abandonedCacheCleanup = cleanupScope.async(start = CoroutineStart.LAZY) {
        clearAbandonedBackupCache(context.cacheDir)
    }

    internal suspend fun prepareScenarioImport(uri: Uri): BackupImportPlan {
        abandonedCacheCleanup.await()
        return importPreparer.prepare(uri)
    }

    internal fun releasePreparedImport(plan: BackupImportPlan): Job = cleanupScope.launch {
        plan.close()
    }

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
            withContext(Dispatchers.IO) {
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

    internal fun releasePreparedExport(plan: PreparedBackupExport) {
        val candidates = plan.release()
        if (candidates.isNotEmpty()) cleanupScope.launch {
            smartRepository.discardUnreferencedConditionImages(candidates)
        }
    }

    internal fun createPreparedScenarioBackup(
        zipFileUri: Uri,
        prepared: PreparedBackupExport,
        screenSize: Point,
    ) = channelFlow {
        val plan = prepared.value
        require(
            plan.format != BackupArchiveFormat.KLICKR_COMPATIBLE || plan.profile != null
        ) { "A Klick'r-compatible export requires an explicit compatibility profile." }
        abandonedCacheCleanup.await()
        archiveWriter.write(
            zipFileUri = zipFileUri,
            plan = plan,
            screenSize = screenSize,
            progress = BackupProgress(
                onError = { send(Backup.Error()) },
                onProgressChanged = { current, max -> send(Backup.Loading(current, max)) },
                onCompleted = { dumbs, smarts, failureCount, compatWarning, omittedComponentCount ->
                    send(Backup.Completed(
                        successCount = dumbs.size + smarts.size,
                        failureCount = failureCount,
                        compatWarning = compatWarning,
                        klickrCompatibleExport = plan.format == BackupArchiveFormat.KLICKR_COMPATIBLE,
                        omittedComponentCount = omittedComponentCount,
                    ))
                },
            ),
        )
    }

    internal fun restorePreparedScenarioBackup(plan: BackupImportPlan, screenSize: Point, allowPartial: Boolean = false) = channelFlow {
        archiveRestorer.restore(
            plan,
            screenSize,
            BackupProgress(
                onError = { error ->
                    send(Backup.Error(
                        malformedArchive = error == BackupError.MALFORMED_ARCHIVE,
                    ))
                },
                onProgressChanged = { current, max -> send(Backup.Loading(current, max)) },
                onVerification = { send(Backup.Verification) },
                onCompleted = { dumbs, smarts, failureCount, compatWarning, _ ->
                    val simpleCopies = dumbs.count { scenario ->
                        insertScenarioCopy(dumbDatabase) { dumbRepository.addDumbScenarioCopy(scenario) }
                    }
                    val smartCopies = smarts.count { scenario ->
                        insertScenarioCopy(smartDatabase) { smartRepository.addScenarioCopy(scenario) }
                    }
                    val successCount = simpleCopies + smartCopies
                    send(Backup.Completed(
                        successCount = successCount,
                        failureCount = failureCount + dumbs.size + smarts.size - successCount,
                        compatWarning = compatWarning,
                    ))
                }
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
