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

    @Test
    fun aboveSearchAreaLabelsHugTopEdgeOfSearchAreaInsteadOfTopOfScreen() {
        // Reproduces mid-screen searchArea where ABOVE has slightly more area than BELOW.
        val searchArea = Rect(24, 1080, 900, 1440)
        val region = DebugOverlayView.findOutsideLabelRegion(
            canvasWidth = 1080f,
            canvasHeight = 2400f,
            searchArea = searchArea,
            outerPad = 36f,
            searchGap = 30f,
            minWidth = 360f,
            minHeight = 78f,
        )!!
        assertEquals(DebugOverlayView.LabelSide.ABOVE, region.side)

        val pills = List(3) {
            DebugOverlayView.LabelPillSize(width = 620f, height = 50f)
        }
        val gapY = 18f
        val placements = DebugOverlayView.computeOutsideLabelPlacements(
            region = region,
            searchArea = searchArea,
            pillSizes = pills,
            itemGapX = 18f,
            itemGapY = gapY,
        )

        assertEquals(3, placements.size)
        val totalHeight = 3f * 50f + 2f * gapY
        // Must sit right above searchArea.top - 30 (region.bottom = 1050), not near top edge (36).
        assertEquals(region.bottom - totalHeight, placements.first().top, 0.01f)
        assertEquals(region.bottom, placements.last().top + 50f, 0.01f)
        assertTrue(placements.first().top > 800f)
    }

    @Test
    fun horizontalLabelRowsAlignNearSearchAreaAndLeftSideHugsRightBoundary() {
        val rightSearchArea = Rect(520, 1400, 980, 1700)
        val belowRegion = DebugOverlayView.LabelRegion(
            left = 36f,
            top = 1730f,
            right = 1044f,
            bottom = 2364f,
            side = DebugOverlayView.LabelSide.BELOW,
        )
        val belowPlacements = DebugOverlayView.computeOutsideLabelPlacements(
            region = belowRegion,
            searchArea = rightSearchArea,
            pillSizes = listOf(DebugOverlayView.LabelPillSize(width = 240f, height = 44f)),
            itemGapX = 16f,
            itemGapY = 16f,
        )
        assertEquals(rightSearchArea.left.toFloat(), belowPlacements.single().left, 0.01f)
        assertEquals(belowRegion.top, belowPlacements.single().top, 0.01f)

        val leftRegion = DebugOverlayView.LabelRegion(
            left = 36f,
            top = 36f,
            right = 490f,
            bottom = 2364f,
            side = DebugOverlayView.LabelSide.LEFT,
        )
        val leftPlacements = DebugOverlayView.computeOutsideLabelPlacements(
            region = leftRegion,
            searchArea = rightSearchArea,
            pillSizes = listOf(DebugOverlayView.LabelPillSize(width = 200f, height = 40f)),
            itemGapX = 16f,
            itemGapY = 16f,
        )
        assertEquals(leftRegion.right - 200f, leftPlacements.single().left, 0.01f)
        assertEquals(rightSearchArea.exactCenterY() - 20f, leftPlacements.single().top, 0.01f)
    }
}
