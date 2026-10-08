/* Copyright (C) 2026 Vibhor Goel. SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.advanced.proof

import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.OCRModelsRepository
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRAlphabet
import io.github.vibhor1102.macrion.code.smart.detectionmodels.text.domain.OCRModelState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A run loads this complete snapshot before its first text observation. */
internal data class ScreenProofOcrModels(
    val detectionPath: String,
    val recognitionPaths: Map<String, String>,
)

/** Read only: unavailable alphabets must be installed by the user before starting the run. */
internal suspend fun prepareScreenProofOcrModels(
    repository: OCRModelsRepository,
    required: Set<OCRAlphabet>,
): ScreenProofOcrModels = withContext(Dispatchers.IO) {
    require(required.isNotEmpty()) { "Text detection needs at least one OCR alphabet." }
    currentCoroutineContext().ensureActive()
    val detection = repository.getDetectionModel()
    currentCoroutineContext().ensureActive()
    val detectionPath = (detection?.state as? OCRModelState.Installed)?.path
    check(!detectionPath.isNullOrBlank()) {
        "The bundled OCR detection model is unavailable. Restart Macrion before running text detection."
    }
    val recognitionPaths = buildMap {
        required.forEach { alphabet ->
            currentCoroutineContext().ensureActive()
            val recognition = repository.getRecognitionModel(alphabet)
            currentCoroutineContext().ensureActive()
            checkNotNull(recognition) {
                "The OCR model for $alphabet is unavailable. Download it in the text alphabet selector before starting the run."
            }
            check(recognition.alphabet == alphabet) { "The OCR model for $alphabet is unavailable." }
            val state = recognition.state
            check(state !is OCRModelState.Downloading) {
                "The OCR model for $alphabet is still downloading. Wait for installation before starting the run."
            }
            val path = (state as? OCRModelState.Installed)?.path
            check(!path.isNullOrBlank()) {
                "The OCR model for $alphabet is unavailable. Download it in the text alphabet selector before starting the run."
            }
            put(alphabet.name, path)
        }
    }
    currentCoroutineContext().ensureActive()
    ScreenProofOcrModels(detectionPath, recognitionPaths)
}
