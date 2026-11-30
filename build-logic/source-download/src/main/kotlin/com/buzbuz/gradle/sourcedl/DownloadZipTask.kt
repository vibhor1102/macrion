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
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

abstract class DownloadZipTask : DefaultTask() {

    @get:Input
    abstract val projectAccount: Property<String>
    @get:Input
    abstract val projectName: Property<String>
    @get:Input
    abstract val projectVersion: Property<String>

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun download() {
        val url = URI(
            "https://github.com/${projectAccount.get()}/${projectName.get()}/archive/refs/tags/${projectVersion.get()}.zip",
        ).toURL()
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 30_000
        connection.readTimeout = 60_000
        try {
            publishDownloadedZip(outputFile.get().asFile, connection::getInputStream)
        } finally {
            connection.disconnect()
        }
    }
}

/** Keep the previous ZIP available until the replacement has a readable central directory. */
internal fun publishDownloadedZip(destination: File, openInput: () -> InputStream) {
    val parent = Files.createDirectories(destination.toPath().toAbsolutePath().parent)
    val staging = Files.createTempFile(parent, ".source-download-", ".zip")
    try {
        openInput().use { input ->
            Files.newOutputStream(staging).use { output -> input.copyTo(output) }
        }
        ZipFile(staging.toFile()).use { archive ->
            check(archive.size() > 0) { "The source archive is empty" }
        }
        Files.move(staging, destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(staging)
    }
}
