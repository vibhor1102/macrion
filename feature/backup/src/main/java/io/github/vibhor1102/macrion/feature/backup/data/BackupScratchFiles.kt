/* Copyright (C) 2026 Vibhor Goel; SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.backup.data

import android.util.Log
import java.io.File

internal const val BACKUP_REVIEW_PREFIX = "backup-review-"
internal const val BACKUP_EXPORT_PREFIX = "backup-export-"

/** Removes files left by earlier processes before the repository starts new backup work. */
internal fun clearAbandonedBackupCache(cacheDir: File) {
    try {
        cacheDir.listFiles()?.forEach { candidate ->
            val removed = when {
                exportArchive.matches(candidate.name) && candidate.isFile -> candidate.delete()
                reviewDirectory.matches(candidate.name) && candidate.isDirectory -> candidate.deleteRecursively()
                else -> return@forEach
            }
            if (!removed) Log.w(TAG, "Could not remove abandoned backup cache entry ${candidate.name}")
        }
    } catch (error: SecurityException) {
        Log.w(TAG, "Could not clear abandoned backup cache", error)
    }
}

/** Remove an operation's private staging files without hiding its original result. */
internal fun removeBackupStagingDirectory(directory: File) {
    try {
        if (!directory.deleteRecursively()) Log.w(TAG, "Could not remove backup staging directory ${directory.name}")
    } catch (error: SecurityException) {
        Log.w(TAG, "Could not remove backup staging directory ${directory.name}", error)
    }
}

private val exportArchive = Regex("${BACKUP_EXPORT_PREFIX}[0-9]+\\.zip")
private val reviewDirectory = Regex("${BACKUP_REVIEW_PREFIX}[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private const val TAG = "BackupScratchFiles"
