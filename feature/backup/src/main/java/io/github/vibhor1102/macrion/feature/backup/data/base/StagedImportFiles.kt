package io.github.vibhor1102.macrion.feature.backup.data.base

import io.github.vibhor1102.macrion.core.base.extensions.hasSameContents
import io.github.vibhor1102.macrion.core.bitmaps.CONDITION_FILE_PREFIX
import java.io.File
import java.io.IOException
import kotlin.random.Random

internal data class PublishedConditionImages(
    val renamedPaths: Map<String, String>,
    val createdPaths: List<String>,
)

/** Promote validated images and track publications separately from files reused in place. */
@Synchronized
internal fun commitStagedFiles(
    stagingDir: File,
    destinationDir: File,
    referencedPaths: Collection<String>,
): PublishedConditionImages {
    val createdFiles = mutableListOf<File>()
    val renamedPaths = mutableMapOf<String, String>()

    try {
        referencedPaths.forEach { path ->
            val stagedFile = resolveContainedFile(stagingDir, path)
            val preferredDestination = resolveContainedFile(destinationDir, path)
            if (!stagedFile.isFile) {
                throw IOException("A validated imported asset is missing: $path")
            }
            val destinationFile = when {
                preferredDestination.createNewFile() -> preferredDestination
                stagedFile.hasSameContents(preferredDestination) -> return@forEach
                else -> destinationDir.reserveConditionImage(stagedFile.extension).also {
                    renamedPaths[path] = it.name
                }
            }
            createdFiles.add(destinationFile)
            stagedFile.inputStream().use { input ->
                destinationFile.outputStream().use { output -> input.copyTo(output) }
            }
        }
    } catch (error: Exception) {
        createdFiles.forEach(File::delete)
        throw error
    }
    return PublishedConditionImages(renamedPaths, createdFiles.map(File::getName))
}

internal fun File.reserveConditionImage(extension: String): File {
    val suffix = if (extension.isEmpty()) "" else ".$extension"
    while (true) {
        val candidate = File(this, "$CONDITION_FILE_PREFIX${Random.nextLong()}$suffix")
        if (candidate.createNewFile()) return candidate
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
