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
package io.github.vibhor1102.macrion.core.smart.detectionmodels.text

import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.domain.OCRDetectionModelPack
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.domain.OCRRecognitionModel
import kotlinx.coroutines.flow.Flow

interface OCRModelsRepository {

    val recognitionModels: Flow<Set<OCRRecognitionModel>>

    fun refreshOcrModels()

    suspend fun getDetectionModelPath(): String?

    suspend fun getDetectionModelPath(pack: OCRDetectionModelPack): String? = getDetectionModelPath()

    suspend fun getRecognitionModelPath(alphabet: OCRAlphabet): String?

    suspend fun downloadRecognitionModel(alphabet: OCRAlphabet)
}
