/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.view

import android.graphics.Rect
import android.os.Build
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.OcrCandidateUiState
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.ScreenConditionResultUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class DebugOverlayViewOcrGeometryTests {

    @Test
    fun nearBorderEdgesSnapStrictlyOutsideSearchAreaToPreventLiveFeedbackLoop() {
        // Reproduces the Serif Regular single-line box inside searchArea Rect(27, 869, 918, 939)
        val searchArea = Rect(27, 869, 918, 939)
        val detectedMatch = Rect(48, 882, 608, 926)

        val snapped = DebugOverlayView.expandAndSnapOcrBounds(
            bounds = detectedMatch,
            searchArea = searchArea,
            marginPx = DebugOverlayView.OCR_MATCH_MARGIN_PX,
        )

        // Left, top, and bottom are within 24px of searchArea -> pushed cleanly outside the search crop.
        assertTrue("Expected snapped.left < searchArea.left, got ${snapped.left}", snapped.left < searchArea.left)
        assertTrue("Expected snapped.top < searchArea.top, got ${snapped.top}", snapped.top < searchArea.top)
        assertTrue("Expected snapped.bottom > searchArea.bottom, got ${snapped.bottom}", snapped.bottom > searchArea.bottom)

        // Right edge sits 310px away from searchArea.right -> uses tight local margin instead of snapping out.
        assertEquals(detectedMatch.right + DebugOverlayView.OCR_MATCH_MARGIN_PX, snapped.right)
    }

    @Test
    fun interiorCandidateBoxesKeepCompactMarginWithoutJumpingOutsidePanel() {
        val largePanel = Rect(28, 865, 890, 1245)
        val middleRow = Rect(56, 1004, 574, 1040)

        val adjusted = DebugOverlayView.expandAndSnapOcrBounds(
            bounds = middleRow,
            searchArea = largePanel,
            marginPx = DebugOverlayView.OCR_CANDIDATE_MARGIN_PX,
        )

        assertEquals(middleRow.left - DebugOverlayView.OCR_CANDIDATE_MARGIN_PX, adjusted.left)
        assertEquals(middleRow.top - DebugOverlayView.OCR_CANDIDATE_MARGIN_PX, adjusted.top)
        assertEquals(middleRow.right + DebugOverlayView.OCR_CANDIDATE_MARGIN_PX, adjusted.right)
        assertEquals(middleRow.bottom + DebugOverlayView.OCR_CANDIDATE_MARGIN_PX, adjusted.bottom)
    }

    @Test
    fun outsideLabelRegionAvoidsSearchAreaAndReturnsNullWhenNoRoomExists() {
        val searchArea = Rect(40, 200, 1040, 600)
        val region = DebugOverlayView.findOutsideLabelRegion(
            canvasWidth = 1080f,
            canvasHeight = 2400f,
            searchArea = searchArea,
            outerPad = 24f,
            searchGap = 20f,
            minWidth = 240f,
            minHeight = 52f,
        )

        assertNotNull(region)
        assertTrue(
            "Label region $region must lie cleanly outside $searchArea",
            region!!.top >= searchArea.bottom + 20f,
        )

        // Almost full-screen search area leaves no room outside any edge -> labels omitted (null).
        val fullscreenArea = Rect(16, 16, 1064, 2384)
        val omitted = DebugOverlayView.findOutsideLabelRegion(
            canvasWidth = 1080f,
            canvasHeight = 2400f,
            searchArea = fullscreenArea,
            outerPad = 24f,
            searchGap = 20f,
            minWidth = 240f,
            minHeight = 52f,
        )
        assertNull(omitted)
    }

    @Test
    fun zeroScoreOcrResultWithEmptyCoordinatesDoesNotCreateFallbackBoundingBox() {
        val searchArea = Rect(40, 200, 900, 420)
        val candidate = OcrCandidateUiState(
            bounds = Rect(56, 220, 420, 260),
            text = "Unmatched Screen Label",
            recognitionConfidence = 0.94,
            matchScore = 0.0,
        )
        val result = ScreenConditionResultUiState(
            positive = false,
            coordinates = Rect(0, 0, 0, 0),
            confidenceRate = 0.0,
            isOcrCondition = true,
            searchArea = searchArea,
            recognizedText = "Unmatched Screen Label",
            ocrCandidates = listOf(candidate),
        )

        val mapped = DebugOverlayView.mapResultsForDisplay(listOf(result))
        assertEquals(1, mapped.size)
        val displayed = mapped.single()
        assertFalse(displayed.positive)
        assertNull("Unmatched zero-score result must not render a fallback bounding box", displayed.bounds)
        assertEquals(searchArea, displayed.searchArea)
        assertEquals(1, displayed.ocrCandidates.size)
    }
}
