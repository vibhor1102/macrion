/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.smart.detectionmodels.text.data

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Shares the model paths and one startup cleanup between bundled extraction and downloads. */
@Singleton
internal class OCRModelStorage @Inject constructor(
    @ApplicationContext context: Context,
    @Dispatcher(IO) ioDispatcher: CoroutineDispatcher,
) {
    val detectionDir: File = context.detectionModelDataDir()
    val detectionInt8Dir: File = context.detectionInt8ModelDataDir()
    private val recognitionRoot: File = context.recognitionModelsDataDir()
    val cacheDir: File = context.cacheDir

    private val cleanup = CoroutineScope(SupervisorJob() + ioDispatcher).async(start = CoroutineStart.LAZY) {
        detectionDir.parentFile?.let(::clearStagingDirectories)
        clearStagingDirectories(recognitionRoot)
        clearAbandonedEntries(cacheDir, OCR_DOWNLOAD_ARCHIVE) { it.isFile && it.delete() }
    }

    fun recognitionDir(alphabet: OCRAlphabet): File = recognitionRoot.recognitionModelDataDir(alphabet)

    suspend fun awaitStagingCleanup() = cleanup.await()

    private fun clearStagingDirectories(parent: File) {
        clearAbandonedEntries(parent, OCR_STAGING_DIRECTORY) { it.isDirectory && it.deleteRecursively() }
    }

    private fun clearAbandonedEntries(parent: File, names: Regex, delete: (File) -> Boolean) {
        try {
            val canonicalParent = parent.canonicalFile
            parent.listFiles().orEmpty().filter { it.name.matches(names) }.forEach { entry ->
                // Do not follow an alias to another directory when pruning interrupted installs.
                if (entry.canonicalFile != canonicalParent.resolve(entry.name)) return@forEach
                if (!delete(entry)) Log.w(TAG, "Could not remove an abandoned OCR staging entry")
            }
        } catch (error: IOException) {
            Log.w(TAG, "Could not clean OCR staging storage", error)
        } catch (error: SecurityException) {
            Log.w(TAG, "Could not access OCR staging storage", error)
        }
    }
}

private val OCR_STAGING_DIRECTORY = Regex(Regex.escape(OCR_STAGING_DIR_PREFIX) + "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val OCR_DOWNLOAD_ARCHIVE = Regex(Regex.escape(OCR_DOWNLOAD_ARCHIVE_PREFIX) + """\d+\.zip""")
private const val TAG = "OCRModelStorage"
