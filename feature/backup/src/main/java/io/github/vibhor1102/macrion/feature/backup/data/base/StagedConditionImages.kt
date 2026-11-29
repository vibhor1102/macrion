/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.feature.backup.data.base

import io.github.vibhor1102.macrion.core.bitmaps.CONDITION_FILE_PREFIX
import io.github.vibhor1102.macrion.feature.backup.data.ext.readAndCopyEntryFile
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.random.Random

/** Keeps the ZIP folder as part of an imported image's identity until scenario paths are rewritten. */
internal class StagedConditionImages(private val directory: File) {
    private val localNameByArchivePath = mutableMapOf<String, String>()
    private val localNamesByOriginalName = mutableMapOf<String, MutableSet<String>>()

    fun extract(zip: ZipInputStream, archivePath: String, format: BackupArchiveFormat) {
        val folder = archivePath.substringBeforeLast('/')
        val archiveName = archivePath.substringAfterLast('/')
        val originalName = if (format == BackupArchiveFormat.MACRION_NATIVE) {
            archiveName.withoutMacrionSubExtension()
        } else archiveName
        val original = resolveContainedFile(directory, originalName)
        val extracted = if (original.exists()) reserveAlternateName(original.extension) else original
        zip.readAndCopyEntryFile(extracted)
        val resolvedName = if (extracted != original && original.hasSameContents(extracted)) {
            extracted.delete()
            originalName
        } else extracted.name

        localNameByArchivePath["$folder/$originalName"] = resolvedName
        localNamesByOriginalName.getOrPut(originalName) { mutableSetOf() }.add(resolvedName)
    }

    fun resolve(folder: String, originalName: String): String? {
        // Validate paths stored in the scenario before looking up staged images.
        resolveContainedFile(directory, originalName)
        return localNameByArchivePath["$folder/$originalName"]
            ?: localNamesByOriginalName[originalName]?.singleOrNull()
    }

    private fun reserveAlternateName(extension: String): File {
        val suffix = if (extension.isEmpty()) "" else ".$extension"
        while (true) {
            val candidate = File(directory, "$CONDITION_FILE_PREFIX${Random.nextLong()}$suffix")
            if (candidate.createNewFile()) return candidate
        }
    }
}
