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

import android.content.Context
import android.util.Log

import io.github.vibhor1102.macrion.core.base.di.Dispatcher
import io.github.vibhor1102.macrion.core.base.di.HiltCoroutineDispatchers.IO
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet

import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext

@Singleton
internal class DirectDownloadModelRemoteDataSource @Inject constructor(
    @ApplicationContext context: Context,
    @param:Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
): RecognitionModelsRemoteDataSource {

    private val _currentlyDownloading: MutableStateFlow<Map<OCRAlphabet, Int>> = MutableStateFlow(emptyMap())
    override val currentlyDownloading: StateFlow<Map<OCRAlphabet, Int>> = _currentlyDownloading

    private val recognitionModelsDataDir: File = context.recognitionModelsDataDir()
    private val cacheDir: File = context.cacheDir

    override suspend fun downloadRecognitionModel(alphabet: OCRAlphabet, onSuccess: () -> Unit) {
        val previous = _currentlyDownloading.getAndUpdate { downloading ->
            if (alphabet in downloading) downloading else downloading + (alphabet to 0)
        }
        if (alphabet in previous) {
            Log.w(TAG, "Ignore download request for $alphabet model")
            return
        }

        fun updateProgress(progress: Int) {
            _currentlyDownloading.update { it + (alphabet to progress) }
        }

        try {
            withContext(ioDispatcher) {
                val destDir = recognitionModelsDataDir.recognitionModelDataDir(alphabet)
                destDir.installModel(RECOGNITION_MODEL_FILES) { staging ->
                    val zip = File.createTempFile("ocr-model-", ".zip", cacheDir)
                    try {
                        download(alphabet.getRecognitionModelUrl(), zip, coroutineContext) {
                            updateProgress(it * 85 / 100)
                        }
                        extractRecognitionModelArchive(zip, staging, coroutineContext) { updateProgress(85 + it * 15 / 100) }
                    } finally {
                        zip.delete()
                    }
                    coroutineContext.ensureActive()
                }
                onSuccess()
            }
        } catch (error: IOException) {
            Log.e(TAG, "Could not install recognition model for $alphabet", error)
        } catch (error: SecurityException) {
            Log.e(TAG, "Access denied while installing recognition model for $alphabet", error)
        } finally {
            _currentlyDownloading.update { it - alphabet }
        }
    }

    private fun download(url: String, destination: File, context: CoroutineContext, onProgress: (Int) -> Unit) {
        context.ensureActive()
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = CONNECTION_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            val totalBytes = connection.contentLengthLong
            connection.inputStream.use { input ->
                destination.outputStream().use { output ->
                    input.copyModelBytes(output, context) { copied ->
                        if (totalBytes > 0) onProgress((copied * 100 / totalBytes).coerceAtMost(100).toInt())
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }
}

private fun OCRAlphabet.getRecognitionModelUrl(): String =
    "${GITHUB_BASE_URL}${name.lowercase()}.zip"

private const val GITHUB_BASE_URL = "https://github.com/vibhor1102/Macrion/releases/download/recognition-models-1.0.0/"
private const val CONNECTION_TIMEOUT_MS = 15_000
private const val READ_TIMEOUT_MS = 30_000
private const val TAG = "DirectDownloadModelRemoteDataSource"
