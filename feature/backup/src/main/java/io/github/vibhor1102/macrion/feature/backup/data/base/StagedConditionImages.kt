/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.feature.backup.data.base

import io.github.vibhor1102.macrion.core.base.extensions.hasSameContents
import io.github.vibhor1102.macrion.core.base.extensions.safeDelete
import io.github.vibhor1102.macrion.feature.backup.data.ext.checkingCancellation
import kotlinx.coroutines.ensureActive
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.coroutines.CoroutineContext

/** Keeps the ZIP folder as part of an imported image's identity until scenario paths are rewritten. */
internal class StagedConditionImages(private val directory: File) {
    private val localNameByArchivePath = mutableMapOf<String, String>()
    private val localNamesByOriginalName = mutableMapOf<String, MutableSet<String>>()

    fun extract(zip: ZipInputStream, archivePath: String, format: BackupArchiveFormat, context: CoroutineContext) {
        context.ensureActive()
        val folder = archivePath.substringBeforeLast('/')
        val archiveName = archivePath.substringAfterLast('/')
        val originalName = if (format == BackupArchiveFormat.MACRION_NATIVE) {
            archiveName.withoutMacrionSubExtension()
        } else archiveName
        val original = resolveContainedFile(directory, originalName)
        val extracted = if (original.createNewFile()) original else directory.reserveConditionImage(original.extension)
        val resolvedName = try {
            extracted.outputStream().use { output -> zip.checkingCancellation(context).copyTo(output) }
            context.ensureActive()
            if (extracted != original && original.hasSameContents(extracted, context::ensureActive)) {
                extracted.safeDelete()
                originalName
            } else extracted.name
        } catch (error: Exception) {
            extracted.safeDelete()
            throw error
        }

        localNameByArchivePath["$folder/$originalName"] = resolvedName
        localNamesByOriginalName.getOrPut(originalName) { mutableSetOf() }.add(resolvedName)
    }

    fun resolve(folder: String, originalName: String): String? {
        // Validate paths stored in the scenario before looking up staged images.
        resolveContainedFile(directory, originalName)
        return localNameByArchivePath["$folder/$originalName"]
            ?: localNamesByOriginalName[originalName]?.singleOrNull()
    }
}
