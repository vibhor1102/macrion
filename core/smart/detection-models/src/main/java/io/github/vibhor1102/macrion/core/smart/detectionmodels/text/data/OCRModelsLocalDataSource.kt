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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class OCRModelLocalDataSource @Inject constructor(
    @param:Dispatcher(IO) private val ioDispatcher: CoroutineDispatcher,
    @ApplicationContext private val context: Context,
    private val storage: OCRModelStorage,
) {

    private val coroutineScopeIo: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val refresh: MutableSharedFlow<Unit> = MutableSharedFlow(replay = 1)

    val recognitionModelsFiles: Flow<Map<OCRAlphabet, String>> = refresh
        .onStart { emit(Unit) }
        .map { listRecognitionModels() }
        .flowOn(ioDispatcher)


    private val defaultModelsInstallation = coroutineScopeIo.launch {
        storage.awaitStagingCleanup()
        ensureDefaultModelsExtracted(context)
        refresh.emit(Unit)
    }

    suspend fun awaitDefaultModels() = defaultModelsInstallation.join()

    fun refreshModelsFiles() {
        coroutineScopeIo.launch {
            Log.i(TAG, "Refreshing text model folder content")
            refresh.emit(Unit)
        }
    }

    fun getDetectionModelDir(): File =
        storage.detectionDir

    fun isDetectionModelAvailable(): Boolean =
        storage.detectionDir.containsModel(DETECTION_MODEL_FILES)

    fun getInt8DetectionModelDir(): File =
        storage.detectionInt8Dir

    suspend fun ensureInt8DetectionModelAvailable(): Boolean = withContext(ioDispatcher) {
        storage.awaitStagingCleanup()
        if (storage.detectionInt8Dir.containsModel(DETECTION_MODEL_FILES)) return@withContext true
        context.extractAssetModel(
            assetDir = "$OCR_MODELS_ASSET_DIR/$OCR_DETECTION_INT8_MODEL_DIR",
            targetDir = storage.detectionInt8Dir,
            requiredFiles = DETECTION_MODEL_FILES,
        )
        storage.detectionInt8Dir.containsModel(DETECTION_MODEL_FILES)
    }

    fun getRecognitionModelDir(alphabet: OCRAlphabet): File =
        storage.recognitionDir(alphabet)

    fun isRecognitionModelAvailable(alphabet: OCRAlphabet): Boolean =
        getRecognitionModelDir(alphabet).containsModel(RECOGNITION_MODEL_FILES)

    /** Ensure that models bundled in the APK assets are extracted to the local storage. */
    private fun ensureDefaultModelsExtracted(context: Context) {
        context.extractAssetModel(
            assetDir = "$OCR_MODELS_ASSET_DIR/$OCR_DETECTION_MODEL_DIR",
            targetDir = getDetectionModelDir(),
            requiredFiles = DETECTION_MODEL_FILES,
        )
        context.extractAssetModel(
            assetDir = "$OCR_MODELS_ASSET_DIR/$OCR_RECOGNITION_MODEL_DIR/${OCRAlphabet.LATIN.toRecognitionModelDataDirName()}",
            targetDir = getRecognitionModelDir(OCRAlphabet.LATIN),
            requiredFiles = RECOGNITION_MODEL_FILES,
        )
    }

    private fun listRecognitionModels(): Map<OCRAlphabet, String> = buildMap {
        for (alphabet in OCRAlphabet.entries) {
            val model = getRecognitionModelDir(alphabet)
            if (model.containsModel(RECOGNITION_MODEL_FILES)) put(alphabet, model.path)
        }
    }
}

private fun Context.extractAssetModel(assetDir: String, targetDir: File, requiredFiles: List<String>) {
    try {
        targetDir.installModel(requiredFiles) { staging ->
            Log.d(TAG, "Extracting OCR model from $assetDir")
            for (filename in requiredFiles) {
                assets.open("$assetDir/$filename").use { input ->
                    staging.resolve(filename).outputStream().use { output -> input.copyTo(output) }
                }
            }
        }
    } catch (error: Exception) {
        Log.e(TAG, "Failed to extract asset model $assetDir", error)
    }
}

private const val TAG = "OCRModelsLocalDataSource"
