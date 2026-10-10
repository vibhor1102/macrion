/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.library

import android.content.Context
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroStore
import io.github.vibhor1102.macrion.advanced.storage.AdvancedMacroFormat
import io.github.vibhor1102.macrion.feature.backup.domain.AdditionalScenarioBackup
import io.github.vibhor1102.macrion.feature.backup.domain.AdditionalBackupEntry
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream
import javax.inject.Inject
import org.json.JSONObject

/** Reuses the bounded portable package and always imports an independently owned copy. */
internal class AdvancedScenarioBackup @Inject constructor(@ApplicationContext context: Context) : AdditionalScenarioBackup {
    private val store = AdvancedMacroStore(File(context.filesDir, "advanced-macros-alpha"))
    override suspend fun export(ids: List<String>): List<AdditionalBackupEntry> = ids.distinct().map { id ->
        require(ID.matches(id)) { "Invalid Advanced macro identifier" }
        AdditionalBackupEntry("advanced/$id.macrion.zip") { output -> store.exportPackage(id, output) }
    }
    override suspend fun restore(path: String, input: InputStream): Boolean? {
        if (!PATH.matches(path)) return null
        store.importPackage(input)
        return true
    }
    override suspend fun restoreStandalone(openInput: () -> InputStream): Int? {
        val recognized = ZipInputStream(openInput()).use { zip ->
            val entry = zip.nextEntry ?: return@use false
            if (entry.name != AdvancedMacroFormat.MANIFEST_FILE) return@use false
            val metadata = AdvancedMacroFormat.readBounded(zip, 2 * AdvancedMacroFormat.MAX_METADATA_BYTES + 1024)
            JSONObject(metadata.toString(Charsets.UTF_8)).optString("format") == "macrion-advanced-macro"
        }
        if (!recognized) return null
        openInput().use(store::importPackage)
        return 1
    }
    private companion object {
        val ID = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        val PATH = Regex("advanced/${ID.pattern}\\.macrion\\.zip")
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class AdvancedScenarioBackupModule {
    @Binds @IntoSet abstract fun backup(implementation: AdvancedScenarioBackup): AdditionalScenarioBackup
}
