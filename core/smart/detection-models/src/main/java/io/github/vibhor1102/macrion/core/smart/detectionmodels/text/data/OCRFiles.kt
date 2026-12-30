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
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import java.io.File
import java.io.IOException
import java.util.UUID


internal const val OCR_MODELS_ASSET_DIR = "models/text"
internal const val OCR_MODELS_DATA_DIR = "models/text"
internal const val OCR_STAGING_DIR_PREFIX = ".model-"
internal const val OCR_DOWNLOAD_ARCHIVE_PREFIX = "ocr-model-"

internal const val OCR_DETECTION_MODEL_DIR = "detect"
internal const val OCR_DETECTION_INT8_MODEL_DIR = "detect-int8-aciq"
internal const val OCR_DETECTION_MODEL_FILE = "det.ncnn.bin"
internal const val OCR_DETECTION_MODEL_PARAMS_FILE = "det.ncnn.param"

internal const val OCR_RECOGNITION_MODEL_DIR = "recognize"
internal const val OCR_RECOGNITION_MODEL_FILE = "rec.ncnn.bin"
internal const val OCR_RECOGNITION_MODEL_PARAMS_FILE = "rec.ncnn.param"
internal const val OCR_RECOGNITION_MODEL_DICTIONARY_FILE = "dict.txt"


internal fun Context.detectionModelDataDir(): File =
    File(filesDir, "$OCR_MODELS_DATA_DIR/$OCR_DETECTION_MODEL_DIR")

internal fun Context.detectionInt8ModelDataDir(): File =
    File(filesDir, "$OCR_MODELS_DATA_DIR/$OCR_DETECTION_INT8_MODEL_DIR")

internal fun Context.recognitionModelsDataDir(): File =
    File(filesDir, "$OCR_MODELS_DATA_DIR/$OCR_RECOGNITION_MODEL_DIR")

internal fun OCRAlphabet.toRecognitionModelDataDirName(): String =
    name.lowercase()

internal fun File.recognitionModelDataDir(alphabet: OCRAlphabet): File =
    File(this, alphabet.toRecognitionModelDataDirName())

internal val DETECTION_MODEL_FILES = listOf(OCR_DETECTION_MODEL_FILE, OCR_DETECTION_MODEL_PARAMS_FILE)
internal val RECOGNITION_MODEL_FILES = listOf(
    OCR_RECOGNITION_MODEL_FILE,
    OCR_RECOGNITION_MODEL_PARAMS_FILE,
    OCR_RECOGNITION_MODEL_DICTIONARY_FILE,
)

internal fun File.containsModel(requiredFiles: List<String>): Boolean =
    requiredFiles.all { name ->
        val file = resolve(name)
        file.isFile && file.length() > 0
    }

/** Publish the model directory only after all its files are ready. */
internal fun File.installModel(requiredFiles: List<String>, populate: (File) -> Unit) {
    if (containsModel(requiredFiles)) return
    val parent = checkNotNull(parentFile)
    if (!parent.mkdirs() && !parent.isDirectory) throw IOException("Could not create model storage at $parent")
    val staging = parent.resolve("$OCR_STAGING_DIR_PREFIX${UUID.randomUUID()}")
    if (!staging.mkdir()) throw IOException("Could not create staging storage at $staging")
    try {
        populate(staging)
        if (!staging.containsModel(requiredFiles)) throw IOException("The model is missing required files")
        publishModel(staging, this, requiredFiles)
    } finally {
        staging.deleteRecursively()
    }
}

// Bundled extraction and downloads can both finish installing the same alphabet.
@Synchronized
private fun publishModel(staging: File, destination: File, requiredFiles: List<String>) {
    if (destination.containsModel(requiredFiles)) return
    if (!destination.deleteRecursively() || !staging.renameTo(destination)) {
        throw IOException("Could not publish the model at $destination")
    }
}
