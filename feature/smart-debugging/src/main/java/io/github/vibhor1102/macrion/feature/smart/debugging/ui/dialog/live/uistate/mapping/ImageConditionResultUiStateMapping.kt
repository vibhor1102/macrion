/*
 * Copyright (C) 2025 Kevin Buzeau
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
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.mapping

import android.graphics.Rect
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventConditionResult
import io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live.DebugLiveEventOccurrence
import io.github.vibhor1102.macrion.core.smart.debugging.utils.formatDebugConfidenceRate
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.OcrCandidateUiState
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.ScreenConditionResultUiState


internal fun DebugLiveEventOccurrence.Screen.toConditionResultsUiState(): List<ScreenConditionResultUiState> =
    conditionsResults.map { result -> result.toConditionUiState() }

internal fun DebugLiveEventConditionResult.Screen.toConditionUiState(): ScreenConditionResultUiState =
    ScreenConditionResultUiState(
        positive = isFulfilled,
        coordinates = detectionArea ?: Rect(),
        confidenceRate = confidenceRate,
        resultText = confidenceRate.formatDebugConfidenceRate(),
        isOcrCondition = condition is ScreenCondition.Text || condition is ScreenCondition.Number,
        recognizedText = recognizedText,
        parsedNumber = detectedNumber,
        ocrCandidates = ocrCandidates.map { candidate ->
            OcrCandidateUiState(
                bounds = candidate.bounds,
                text = candidate.text,
                recognitionConfidence = candidate.recognitionConfidence,
                matchScore = candidate.matchScore,
            )
        },
        searchArea = when (val cond = condition) {
            is ScreenCondition.Text -> cond.detectionArea
            is ScreenCondition.Number -> cond.detectionArea
            else -> null
        },
    )