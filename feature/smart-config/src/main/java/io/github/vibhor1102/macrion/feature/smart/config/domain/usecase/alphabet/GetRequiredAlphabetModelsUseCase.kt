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
package io.github.vibhor1102.macrion.feature.smart.config.domain.usecase.alphabet

import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.OCRModelsRepository
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.smart.detectionmodels.text.domain.OCRRecognitionModel
import io.github.vibhor1102.macrion.core.domain.IRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import javax.inject.Inject

class GetRequiredAlphabetModelsUseCase @Inject constructor(
    private val smartRepository: IRepository,
    private val ocrModelsRepository: OCRModelsRepository,
) {

    operator fun invoke(scenarioId: Long): Flow<List<OCRRecognitionModel>> = smartRepository
        .observeScenarioOCRAlphabets(scenarioId)
        .mapModels(ocrModelsRepository.recognitionModels)

    private fun Flow<Set<OCRAlphabet>>.mapModels(models: Flow<Set<OCRRecognitionModel>>): Flow<List<OCRRecognitionModel>> =
        combine(models) { requiredSet, modelList ->
            buildList {
                requiredSet.forEach { required ->
                    modelList.find { model -> model.alphabet == required }?.let { model ->
                        add(model)
                    }
                }
            }
        }
}
