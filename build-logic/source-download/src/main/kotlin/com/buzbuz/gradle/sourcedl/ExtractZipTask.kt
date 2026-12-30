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
package com.buzbuz.gradle.sourcedl

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.zip.CRC32
import java.util.zip.ZipException
import java.util.zip.ZipFile

abstract class ExtractZipTask : DefaultTask() {

    @get:Input
    abstract val sourceVersion: Property<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val inputZipFile: RegularFileProperty

    @get:Input
    abstract val fileFiltersRegexes: ListProperty<String>

    @get:Input
    abstract val foldersMapping: MapProperty<String, String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun extract() {
        extractSourceZip(
            archive = inputZipFile.get().asFile,
            destination = outputDirectory.get().asFile,
            version = sourceVersion.get(),
            filters = fileFiltersRegexes.get().map(::Regex),
            mapping = foldersMapping.get(),
        )
    }
}

/** Prepare a whole tree before replacing the previous generated sources. */
internal fun extractSourceZip(
    archive: File,
    destination: File,
    version: String,
    filters: List<Regex>,
    mapping: Map<String, String>,
) {
    val parent = Files.createDirectories(destination.toPath().toAbsolutePath().parent)
    val staging = Files.createTempDirectory(parent, ".source-extract-")
    val buffer = ByteArray(64 * 1024)
    val crc = CRC32()
    val createdDirs = HashSet<Path>()
    try {
        ZipFile(archive).use { zip ->
            for (entry in zip.entries().asSequence()) {
                if (entry.isDirectory) continue
                val path = entry.name.substringAfter('/', missingDelimiterValue = "")
                if (filters.isNotEmpty() && filters.none { it.matches(path) }) continue

                val rule = mapping.entries.firstOrNull { path.startsWith(it.key) }
                val mappedPath = if (rule == null) path else rule.value + path.removePrefix(rule.key)
                val output = staging.resolve(mappedPath).normalize()
                if (output == staging || !output.startsWith(staging)) {
                    throw IOException("Invalid source archive output path: ${entry.name}")
                }
                val outputParent = output.parent
                if (createdDirs.add(outputParent)) {
                    Files.createDirectories(outputParent)
                }
                crc.reset()
                var bytesWritten = 0L
                zip.getInputStream(entry).use { input ->
                    Files.newOutputStream(output, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                        .use { stream ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                if (read > 0) {
                                    crc.update(buffer, 0, read)
                                    stream.write(buffer, 0, read)
                                    bytesWritten += read
                                }
                            }
                        }
                }
                if (bytesWritten != entry.size || crc.value != entry.crc) {
                    throw ZipException("Corrupt source archive entry: ${entry.name}")
                }
            }
        }
        Files.writeString(staging.resolve("version.txt"), version)

        publishSourceTree(staging, destination.toPath().toAbsolutePath())
    } finally {
        staging.toFile().deleteRecursively()
    }
}

internal fun publishSourceTree(staging: Path, destination: Path) {
    if (!Files.exists(destination)) {
        Files.move(staging, destination)
        return
    }

    val backupDirectory = Files.createTempDirectory(destination.toAbsolutePath().parent, ".source-previous-")
    val previous = backupDirectory.resolve("tree")
    var keepPrevious = false
    try {
        Files.move(destination, previous)
        try {
            Files.move(staging, destination)
        } catch (publicationFailure: Exception) {
            try {
                Files.move(previous, destination)
            } catch (restoreFailure: Exception) {
                keepPrevious = true
                throw IOException("Could not publish sources. The previous tree is at $previous", publicationFailure)
                    .apply { addSuppressed(restoreFailure) }
            }
            throw publicationFailure
        }
    } finally {
        if (!keepPrevious) backupDirectory.toFile().deleteRecursively()
    }
}
