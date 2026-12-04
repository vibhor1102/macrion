/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.backup.domain

import io.github.vibhor1102.macrion.feature.backup.data.BackupImportPlan
import io.github.vibhor1102.macrion.feature.backup.data.clearAbandonedBackupCache
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.io.File

internal class BackupCleanup(
    cacheDir: File,
    ioDispatcher: CoroutineDispatcher,
    private val discardUnreferencedImages: suspend (List<String>) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val abandonedCacheCleanup = scope.async(start = CoroutineStart.LAZY) {
        clearAbandonedBackupCache(cacheDir)
    }

    suspend fun awaitInitialCleanup() = abandonedCacheCleanup.await()

    fun releaseImport(plan: BackupImportPlan): Job = scope.launch { plan.close() }

    fun releaseExport(plan: PreparedBackupExport) {
        val candidates = plan.release()
        if (candidates.isNotEmpty()) scope.launch { discardUnreferencedImages(candidates) }
    }
}
