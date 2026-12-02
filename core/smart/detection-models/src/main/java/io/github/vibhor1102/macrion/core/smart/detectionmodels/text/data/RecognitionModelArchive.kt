/*
 * Copyright (C) 2026 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.smart.detectionmodels.text.data

import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlin.coroutines.CoroutineContext

/** Extract models that are either at the ZIP root or wrapped in a directory. */
internal fun extractRecognitionModelArchive(
    zipFile: File,
    staging: File,
    context: CoroutineContext,
    onProgress: (Int) -> Unit,
) {
    context.ensureActive()
    val totalEntries = ZipFile(zipFile).use { it.size() }
    if (totalEntries == 0) throw IOException("The recognition model archive is empty")

    val requiredNames = mutableSetOf<String>()
    val stagingPath = staging.canonicalPath + File.separator
    ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
        var processed = 0
        while (true) {
            context.ensureActive()
            val entry = zip.nextEntry ?: break
            if (!entry.isDirectory) {
                // The model files may be wrapped in a directory in the archive.
                val name = entry.name.substringAfterLast('/').substringAfterLast('\\')
                if (name in RECOGNITION_MODEL_FILES && !requiredNames.add(name)) {
                    throw IOException("Recognition archive contains more than one $name")
                }
                val destination = staging.resolve(name).canonicalFile
                if (!destination.path.startsWith(stagingPath)) {
                    throw IOException("Archive entry resolves outside the model directory: ${entry.name}")
                }
                destination.outputStream().use { zip.copyModelBytes(it, context) }
            }
            zip.closeEntry()
            processed++
            onProgress((processed * 100L / totalEntries).coerceAtMost(100).toInt())
        }
    }
}

internal fun InputStream.copyModelBytes(
    output: OutputStream,
    context: CoroutineContext,
    onProgress: (Long) -> Unit = {},
) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var copied = 0L
    while (true) {
        context.ensureActive()
        val count = read(buffer)
        if (count == -1) return
        context.ensureActive()
        output.write(buffer, 0, count)
        copied += count
        onProgress(copied)
    }
}
