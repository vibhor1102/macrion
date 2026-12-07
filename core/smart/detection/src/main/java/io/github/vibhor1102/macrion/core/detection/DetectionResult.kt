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
package io.github.vibhor1102.macrion.core.detection

import android.graphics.Point
import android.graphics.Rect

/**
 * One text block detected and recognized by OCR inside the detection area.
 */
data class OcrCandidateBox(
    val bounds: Rect,
    val text: String,
    val recognitionConfidence: Double,
    val matchScore: Double,
)

/**
 * The results of a condition detection.
 * @param isDetected true if the condition have been detected. false if not.
 * @param confidenceRate confidence rate of the algorithm for this result
 * @param position contains the center of the detected condition in screen coordinates.
 * @param size size of the detected condition.
 * @param numberDetected defined only for a positive number capture request, null for others.
 * @param recognizedText raw OCR string of the winning/best candidate, when OCR ran.
 * @param ocrCandidates all text blocks found inside the OCR search area.
 */
data class DetectionResult(
    val isDetected: Boolean = false,
    val confidenceRate: Double = 0.0,
    val position: Point = Point(),
    val size: Point = Point(),
    val numberDetected: Double? = null,
    val recognizedText: String? = null,
    val ocrCandidates: List<OcrCandidateBox> = emptyList(),
)

/** Build the detection result object from a native call returned value. */
internal fun DoubleArray?.toDetectionResult(
    recognizedText: String? = null,
    ocrCandidates: List<OcrCandidateBox> = emptyList(),
): DetectionResult {
    if (this == null || size < 7) {
        return DetectionResult(
            recognizedText = recognizedText,
            ocrCandidates = ocrCandidates,
        )
    }

    val numberDetected = this[6]
    return DetectionResult(
        isDetected = this[0] > 0.5,
        position = Point(this[1].toInt(), this[2].toInt()),
        size = Point(this[3].toInt(), this[4].toInt()),
        confidenceRate = this[5],
        numberDetected = if (numberDetected == -Double.MAX_VALUE) null else numberDetected,
        recognizedText = recognizedText,
        ocrCandidates = ocrCandidates,
    )
}
