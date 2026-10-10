/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.backup.domain

import dagger.Module
import dagger.multibindings.Multibinds
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.io.InputStream
import java.io.OutputStream

/** App-owned scenario formats share the native backup UI without depending on app storage here. */
interface AdditionalScenarioBackup {
    suspend fun export(ids: List<String>): List<AdditionalBackupEntry>
    /** Return null for unrecognized paths. Leave the enclosing ZIP stream open. */
    suspend fun restore(path: String, input: InputStream): Boolean?
    /** Probe without mutations; return null if this is another archive format. */
    suspend fun restoreStandalone(openInput: () -> InputStream): Int? = null
}

data class AdditionalBackupEntry(val path: String, val write: suspend (OutputStream) -> Unit)

@Module
@InstallIn(SingletonComponent::class)
abstract class AdditionalScenarioBackupModule {
    @Multibinds abstract fun additionalScenarioBackups(): Set<AdditionalScenarioBackup>
}
