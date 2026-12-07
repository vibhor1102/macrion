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
package io.github.vibhor1102.macrion.core.smart.debugging.domain.model.live

import android.graphics.Rect
import io.github.vibhor1102.macrion.core.domain.model.condition.Condition
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition

/** One OCR text block observed while evaluating a Text or Number condition. */
data class DebugOcrCandidate(
    val bounds: Rect,
    val text: String,
    val recognitionConfidence: Double,
    val matchScore: Double,
)

/** Event Condition results during a live debugging session. */
sealed interface DebugLiveEventConditionResult {

    /** The condition that triggered this result. */
    val condition: Condition
    /** Tells if the condition have been fulfilled or not. */
    val isFulfilled: Boolean

    /**
     * @param isDetected tells if the image of this condition have been detected or not.
     * @param confidenceRate the confidence rate of the detection algorithm on this result. Between [0 - 1].
     * @param detectionArea the area of the image that have been detected. Null if not detected.
     */
    data class Screen(
        override val condition: ScreenCondition,
        override val isFulfilled: Boolean,
        val isDetected: Boolean,
        val confidenceRate: Double,
        val detectionArea: Rect?,
        val recognizedText: String? = null,
        val detectedNumber: Double? = null,
        val ocrCandidates: List<DebugOcrCandidate> = emptyList(),
    ) : DebugLiveEventConditionResult

    data class Trigger(
        override val condition: TriggerCondition,
        override val isFulfilled: Boolean,
    ) : DebugLiveEventConditionResult

}