/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.processing.data

import android.util.Log

import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.OCRModelsRepository

/** Resolved OCR model paths required by a scenario's text/number conditions. */
internal data class OcrModelSignature(
    val detectionPath: String,
    val recognitionPaths: Map<String, String>,
) {
    val isEmpty: Boolean get() = recognitionPaths.isEmpty()

    /** True when every alphabet and exact model path in [required] is already loaded. */
    fun covers(required: OcrModelSignature): Boolean =
        required.isEmpty || (
            detectionPath == required.detectionPath &&
                required.recognitionPaths.all { (id, path) -> recognitionPaths[id] == path }
            )

    companion object {
        val EMPTY = OcrModelSignature(detectionPath = "", recognitionPaths = emptyMap())
    }
}

/**
 * Resolve the exact OCR detection/recognition model paths required by [screenEvents].
 * Returns [OcrModelSignature.EMPTY] if the scenario has no OCR conditions, or null if any required model is missing.
 */
internal suspend fun resolveRequiredOcrModels(
    models: OCRModelsRepository,
    screenEvents: List<ScreenEvent>,
): OcrModelSignature? {
    val requiredAlphabets = buildSet {
        for (event in screenEvents) {
            for (condition in event.conditions) {
                when (condition) {
                    is ScreenCondition.Text -> add(condition.alphabet)
                    is ScreenCondition.Number -> add(OCRAlphabet.LATIN)
                    else -> Unit
                }
            }
        }
    }
    if (requiredAlphabets.isEmpty()) return OcrModelSignature.EMPTY

    val detectionPath = models.getDetectionModelPath()
    val recognitionPaths = buildMap {
        for (alphabet in requiredAlphabets) {
            val path = models.getRecognitionModelPath(alphabet) ?: continue
            put(alphabet.name, path)
        }
    }
    if (detectionPath.isNullOrEmpty() || recognitionPaths.size != requiredAlphabets.size) {
        Log.e(TAG, "Can't start detection, OCR models config is invalid. " +
                "Detection:$detectionPath; Recognition:$recognitionPaths")
        return null
    }

    return OcrModelSignature(detectionPath, recognitionPaths)
}

/** Load the recognition models needed by this scenario before processing frames. */
internal suspend fun ImageDetector.loadRequiredOcrModels(
    models: OCRModelsRepository,
    screenEvents: List<ScreenEvent>,
): Boolean {
    val required = resolveRequiredOcrModels(models, screenEvents) ?: return false
    if (required.isEmpty) return true
    return loadTextDetectionModels(required.detectionPath, required.recognitionPaths)
}

private const val TAG = "DetectorEngine"
