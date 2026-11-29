package io.github.vibhor1102.macrion.feature.backup.data.base

import java.io.DataInputStream
import java.io.File
import java.io.IOException

/** Promote validated staged files without leaving a partial result if promotion fails. */
@Synchronized
internal fun commitStagedFiles(
    stagingDir: File,
    destinationDir: File,
    referencedPaths: Collection<String>,
) {
    val createdFiles = mutableListOf<File>()

    try {
        referencedPaths.forEach { path ->
            val stagedFile = resolveContainedFile(stagingDir, path)
            val destinationFile = resolveContainedFile(destinationDir, path)
            if (!stagedFile.isFile) {
                throw IOException("A validated imported asset is missing: $path")
            }
            if (destinationFile.createNewFile()) {
                createdFiles.add(destinationFile)
                stagedFile.inputStream().use { input ->
                    destinationFile.outputStream().use { output -> input.copyTo(output) }
                }
            } else {
                if (!stagedFile.hasSameContents(destinationFile)) {
                    throw IOException("An imported asset conflicts with an existing local file: $path")
                }
            }
        }
    } catch (error: Exception) {
        createdFiles.forEach(File::delete)
        throw error
    }
}

internal fun File.hasSameContents(other: File): Boolean {
    var remaining = length()
    if (!other.isFile || remaining != other.length()) return false

    DataInputStream(inputStream()).use { left ->
        DataInputStream(other.inputStream()).use { right ->
            val leftBuffer = ByteArray(DEFAULT_BUFFER_SIZE)
            val rightBuffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (remaining > 0) {
                val count = minOf(remaining, leftBuffer.size.toLong()).toInt()
                left.readFully(leftBuffer, 0, count)
                right.readFully(rightBuffer, 0, count)
                for (index in 0 until count) {
                    if (leftBuffer[index] != rightBuffer[index]) return false
                }
                remaining -= count
            }
            return left.read() == -1 && right.read() == -1
        }
    }
}

internal fun resolveContainedFile(directory: File, relativePath: String): File {
    val canonicalDirectory = directory.canonicalFile
    val candidatePath = File(canonicalDirectory, relativePath).canonicalPath
    val directoryPrefix = canonicalDirectory.path.trimEnd(File.separatorChar) + File.separator
    if (candidatePath.startsWith(directoryPrefix)) {
        val candidate = File(candidatePath)
        if (candidate.parentFile == canonicalDirectory) return candidate
    }
    throw IOException("An imported asset path is not a safe local filename: $relativePath")
}
