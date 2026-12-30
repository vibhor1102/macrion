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
package io.github.vibhor1102.macrion.core.processing.domain.model

import android.graphics.Point
import android.graphics.Rect
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.processing.data.semantic.DetectionSource
import io.github.vibhor1102.macrion.core.processing.data.semantic.SemanticFallbackReason

/** One OCR candidate detected while evaluating a Text or Number condition. */
data class ProcessedOcrCandidate(
    val bounds: Rect,
    val text: String,
    val recognitionConfidence: Double,
    val matchScore: Double,
)

/** Result of the processing of a condition, provided by the detection engine. */
sealed class ProcessedConditionResult {

    /** Tells if the condition has been fulfilled or not.*/
    abstract val isFulfilled: Boolean

    /**
     * Results for an ScreenCondition.
     *
     * @param haveBeenDetected true if the condition have been detected, false if not.
     * @param condition the condition that triggered this result.
     * @param confidenceRate the confidence rate of the detection algorithm on this result. Between [0 - 1].
     * @param position the position at which the condition have been detected. Null if not detected.
     * @param detectionSource distinguishes pixel/OCR detection from native accessibility semantic matching.
     * @param semanticFallbackReason non-null when semantic evaluation could not safely decide.
     */
    data class Screen(
        override val isFulfilled: Boolean,
        val haveBeenDetected: Boolean,
        val condition: ScreenCondition,
        val confidenceRate: Double,
        val position: Point?,
        val size: Point?,
        val recognizedText: String? = null,
        val detectedNumber: Double? = null,
        val ocrCandidates: List<ProcessedOcrCandidate> = emptyList(),
        val detectionSource: DetectionSource = DetectionSource.PIXEL_DETECTION,
        val semanticFallbackReason: SemanticFallbackReason? = null,
    ) : ProcessedConditionResult()

    /**
     * Results for a TriggerCondition.
     *
     * @param condition the condition that triggered this result.
     */
    data class Trigger(
        override val isFulfilled: Boolean,
        val condition: TriggerCondition,
    )  : ProcessedConditionResult()
}