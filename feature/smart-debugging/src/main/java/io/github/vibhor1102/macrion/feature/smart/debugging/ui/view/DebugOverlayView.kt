package io.github.vibhor1102.macrion.feature.smart.debugging.ui.view

import android.content.Context
import android.graphics.Color
import android.graphics.Rect

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.OcrCandidateUiState
import io.github.vibhor1102.macrion.feature.smart.debugging.ui.dialog.live.uistate.ScreenConditionResultUiState
import kotlin.math.roundToInt

/** Compose renderer for the condition-detection outlines shown in testing overlays. */
internal class DebugOverlayView(context: Context) : AbstractComposeView(context) {

    private var displayedResults by mutableStateOf(emptyList<DisplayedResult>())
    private var isOcrBoxesVisible by mutableStateOf(false)

    fun setShowOcrBoxes(show: Boolean) {
        isOcrBoxesVisible = show
    }

    fun setResults(newResults: List<ScreenConditionResultUiState>) {
        displayedResults = mapResultsForDisplay(newResults)
    }

    fun clear() {
        displayedResults = emptyList()
    }

    @Composable
    override fun Content() {
        val results = displayedResults
        val inspectOcr = isOcrBoxesVisible
        val textMeasurer = rememberTextMeasurer()

        Canvas(Modifier.fillMaxSize()) {
            results.forEach { result ->
                if (inspectOcr && result.isOcrCondition) {
                    drawOcrInspection(result, textMeasurer)
                }

                result.bounds?.let { bounds ->
                    if (result.isOcrCondition) {
                        val matchColor = if (result.positive) OcrMatchPositiveColor else OcrMatchNegativeColor
                        drawCornerBrackets(
                            color = matchColor,
                            left = bounds.left.toFloat(),
                            top = bounds.top.toFloat(),
                            right = bounds.right.toFloat(),
                            bottom = bounds.bottom.toFloat(),
                            strokeWidth = OCR_MATCH_OUTLINE_WIDTH_PX,
                            maxArmPx = 10.dp.toPx(),
                        )
                    } else {
                        drawRect(
                            color = if (result.positive) ComposeColor(Color.GREEN) else ComposeColor(Color.RED),
                            topLeft = Offset(bounds.left.toFloat(), bounds.top.toFloat()),
                            size = Size(bounds.width().toFloat(), bounds.height().toFloat()),
                            style = Stroke(width = OUTLINE_WIDTH_PX),
                        )
                    }
                }
            }
        }
    }

    private fun DrawScope.drawOcrInspection(
        result: DisplayedResult,
        textMeasurer: TextMeasurer,
    ) {
        result.searchArea?.let { area ->
            val pad = SEARCH_AREA_OUTER_PAD_PX
            drawRect(
                color = SearchAreaStrokeColor,
                topLeft = Offset((area.left - pad).toFloat(), (area.top - pad).toFloat()),
                size = Size((area.width() + pad * 2).toFloat(), (area.height() + pad * 2).toFloat()),
                style = Stroke(
                    width = SEARCH_AREA_WIDTH_PX,
                    pathEffect = SearchAreaDashEffect,
                ),
            )
        }

        val visibleCandidates = result.ocrCandidates.filter { it.bounds.width() > 0 && it.bounds.height() > 0 }
        visibleCandidates.forEachIndexed { index, candidate ->
            val box = expandAndSnapOcrBounds(candidate.bounds, result.searchArea, OCR_CANDIDATE_MARGIN_PX)
            val color = CandidatePalette[index % CandidatePalette.size]
            drawCornerBrackets(
                color = color,
                left = box.left.toFloat(),
                top = box.top.toFloat(),
                right = box.right.toFloat(),
                bottom = box.bottom.toFloat(),
                strokeWidth = CANDIDATE_OUTLINE_WIDTH_PX,
                maxArmPx = 6.dp.toPx(),
            )
        }

        val searchArea = result.searchArea ?: return
        val labeledCandidates = visibleCandidates
            .mapIndexedNotNull { index, candidate ->
                if (candidate.text.isEmpty()) null
                else IndexedValue(index, candidate)
            }
            .take(MAX_OUTSIDE_LABELS)
        if (labeledCandidates.isEmpty()) return

        val outsideRegion = findOutsideLabelRegion(
            canvasWidth = size.width,
            canvasHeight = size.height,
            searchArea = searchArea,
            outerPad = 12.dp.toPx(),
            searchGap = 10.dp.toPx(),
            minWidth = 120.dp.toPx(),
            minHeight = 26.dp.toPx(),
        ) ?: return

        drawOutsideCandidateLabels(
            region = outsideRegion,
            candidates = labeledCandidates,
            textMeasurer = textMeasurer,
        )
    }

    private fun DrawScope.drawOutsideCandidateLabels(
        region: LabelRegion,
        candidates: List<IndexedValue<OcrCandidateUiState>>,
        textMeasurer: TextMeasurer,
    ) {
        val pillPadStart = 8.dp.toPx()
        val pillPadEnd = 8.dp.toPx()
        val pillPadY = 4.dp.toPx()
        val dotRadius = 3.dp.toPx()
        val dotGap = 6.dp.toPx()
        val itemGapX = 6.dp.toPx()
        val itemGapY = 6.dp.toPx()
        val pillRadius = 6.dp.toPx()

        val maxRegionWidth = (region.right - region.left).coerceAtLeast(1f)
        val maxTextWidth = (maxRegionWidth - pillPadStart - pillPadEnd - dotRadius * 2f - dotGap)
            .roundToInt()
            .coerceAtLeast(1)

        var cursorX = region.left
        var cursorY = region.top
        var rowHeight = 0f

        for ((index, candidate) in candidates) {
            val measured = textMeasurer.measure(
                text = buildCandidateLabel(candidate),
                style = CandidateLabelTextStyle,
                maxLines = 1,
                constraints = Constraints(maxWidth = maxTextWidth),
            )
            val pillWidth = (measured.size.width + pillPadStart + pillPadEnd + dotRadius * 2f + dotGap)
                .coerceAtMost(maxRegionWidth)
            val pillHeight = measured.size.height + pillPadY * 2f

            if (cursorX > region.left && cursorX + pillWidth > region.right) {
                cursorX = region.left
                cursorY += rowHeight + itemGapY
                rowHeight = 0f
            }
            if (cursorY + pillHeight > region.bottom) break

            val dotColor = CandidatePalette[index % CandidatePalette.size].copy(alpha = 0.95f)
            drawRoundRect(
                color = CandidateLabelBackground,
                topLeft = Offset(cursorX, cursorY),
                size = Size(pillWidth, pillHeight),
                cornerRadius = CornerRadius(pillRadius, pillRadius),
            )
            drawCircle(
                color = dotColor,
                radius = dotRadius,
                center = Offset(cursorX + pillPadStart + dotRadius, cursorY + pillHeight / 2f),
            )
            drawText(
                textLayoutResult = measured,
                topLeft = Offset(cursorX + pillPadStart + dotRadius * 2f + dotGap, cursorY + pillPadY),
            )

            cursorX += pillWidth + itemGapX
            rowHeight = maxOf(rowHeight, pillHeight)
        }
    }

    private fun DrawScope.drawCornerBrackets(
        color: ComposeColor,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        strokeWidth: Float,
        maxArmPx: Float,
    ) {
        val w = (right - left).coerceAtLeast(1f)
        val h = (bottom - top).coerceAtLeast(1f)
        val armX = minOf(maxArmPx, w * 0.28f).coerceAtLeast(4f)
        val armY = minOf(maxArmPx, h * 0.35f).coerceAtLeast(4f)

        // Top-left
        drawLine(color, Offset(left, top), Offset(left + armX, top), strokeWidth)
        drawLine(color, Offset(left, top), Offset(left, top + armY), strokeWidth)
        // Top-right
        drawLine(color, Offset(right - armX, top), Offset(right, top), strokeWidth)
        drawLine(color, Offset(right, top), Offset(right, top + armY), strokeWidth)
        // Bottom-left
        drawLine(color, Offset(left, bottom), Offset(left + armX, bottom), strokeWidth)
        drawLine(color, Offset(left, bottom - armY), Offset(left, bottom), strokeWidth)
        // Bottom-right
        drawLine(color, Offset(right - armX, bottom), Offset(right, bottom), strokeWidth)
        drawLine(color, Offset(right, bottom - armY), Offset(right, bottom), strokeWidth)
    }

    private fun buildCandidateLabel(candidate: OcrCandidateUiState): String {
        val confPct = (candidate.recognitionConfidence * 100.0).roundToInt().coerceIn(0, 100)
        return "\"${candidate.text}\" · $confPct%"
    }

    internal data class LabelRegion(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    internal data class DisplayedResult(
        val positive: Boolean,
        val isOcrCondition: Boolean,
        val bounds: Rect?,
        val searchArea: Rect? = null,
        val ocrCandidates: List<OcrCandidateUiState> = emptyList(),
    )

    internal companion object {
        const val CONDITION_BORDERS_MARGIN_PX = 20
        const val OCR_MATCH_MARGIN_PX = 6
        const val OCR_CANDIDATE_MARGIN_PX = 6
        const val OCR_EDGE_SNAP_DISTANCE_PX = 24
        const val OCR_OUTSIDE_CLEARANCE_PX = 3
        const val SEARCH_AREA_OUTER_PAD_PX = 3

        internal fun mapResultsForDisplay(newResults: List<ScreenConditionResultUiState>): List<DisplayedResult> =
            newResults.mapNotNull { result ->
                val hasPrimaryBounds = result.coordinates.width() > 0 && result.coordinates.height() > 0
                val hasOcrDetails = result.searchArea != null || result.ocrCandidates.isNotEmpty()
                if (!hasPrimaryBounds && !hasOcrDetails && !result.positive) {
                    return@mapNotNull null
                }
                val margin = if (result.isOcrCondition) OCR_MATCH_MARGIN_PX else CONDITION_BORDERS_MARGIN_PX
                DisplayedResult(
                    positive = result.positive,
                    isOcrCondition = result.isOcrCondition,
                    bounds = if (hasPrimaryBounds) {
                        if (result.isOcrCondition) {
                            expandAndSnapOcrBounds(result.coordinates, result.searchArea, margin)
                        } else {
                            Rect(
                                result.coordinates.left - margin,
                                result.coordinates.top - margin,
                                result.coordinates.right + margin,
                                result.coordinates.bottom + margin,
                            )
                        }
                    } else null,
                    searchArea = result.searchArea,
                    ocrCandidates = result.ocrCandidates,
                )
            }

        /**
         * Expand OCR inspection bounds away from text strokes and snap any edge near [searchArea]'s
         * border outside the search crop so live MediaProjection capture cannot feed overlay pixels
         * back into DBNet/SVTR on the next frame.
         */
        internal fun expandAndSnapOcrBounds(bounds: Rect, searchArea: Rect?, marginPx: Int): Rect {
            var left = bounds.left - marginPx
            var top = bounds.top - marginPx
            var right = bounds.right + marginPx
            var bottom = bounds.bottom + marginPx

            if (searchArea != null) {
                if (bounds.left - searchArea.left <= OCR_EDGE_SNAP_DISTANCE_PX) {
                    left = minOf(left, searchArea.left - SEARCH_AREA_OUTER_PAD_PX - OCR_OUTSIDE_CLEARANCE_PX)
                }
                if (bounds.top - searchArea.top <= OCR_EDGE_SNAP_DISTANCE_PX) {
                    top = minOf(top, searchArea.top - SEARCH_AREA_OUTER_PAD_PX - OCR_OUTSIDE_CLEARANCE_PX)
                }
                if (searchArea.right - bounds.right <= OCR_EDGE_SNAP_DISTANCE_PX) {
                    right = maxOf(right, searchArea.right + SEARCH_AREA_OUTER_PAD_PX + OCR_OUTSIDE_CLEARANCE_PX)
                }
                if (searchArea.bottom - bounds.bottom <= OCR_EDGE_SNAP_DISTANCE_PX) {
                    bottom = maxOf(bottom, searchArea.bottom + SEARCH_AREA_OUTER_PAD_PX + OCR_OUTSIDE_CLEARANCE_PX)
                }
            }
            return Rect(left, top, right, bottom)
        }

        internal fun findOutsideLabelRegion(
            canvasWidth: Float,
            canvasHeight: Float,
            searchArea: Rect,
            outerPad: Float,
            searchGap: Float,
            minWidth: Float,
            minHeight: Float,
        ): LabelRegion? {
            val below = LabelRegion(
                left = outerPad,
                top = searchArea.bottom + searchGap,
                right = canvasWidth - outerPad,
                bottom = canvasHeight - outerPad,
            )
            val above = LabelRegion(
                left = outerPad,
                top = outerPad,
                right = canvasWidth - outerPad,
                bottom = searchArea.top - searchGap,
            )
            val right = LabelRegion(
                left = searchArea.right + searchGap,
                top = outerPad,
                right = canvasWidth - outerPad,
                bottom = canvasHeight - outerPad,
            )
            val left = LabelRegion(
                left = outerPad,
                top = outerPad,
                right = searchArea.left - searchGap,
                bottom = canvasHeight - outerPad,
            )

            return listOf(below, above, right, left)
                .filter { it.width >= minWidth && it.height >= minHeight }
                .maxByOrNull { it.width * it.height }
        }
        const val OUTLINE_WIDTH_PX = 10f
        const val OCR_MATCH_OUTLINE_WIDTH_PX = 2.5f
        const val CANDIDATE_OUTLINE_WIDTH_PX = 1.6f
        const val SEARCH_AREA_WIDTH_PX = 2f
        const val MAX_OUTSIDE_LABELS = 10

        val OcrMatchPositiveColor = ComposeColor(0x7500E676)
        val OcrMatchNegativeColor = ComposeColor(0x70FF5252)
        val SearchAreaStrokeColor = ComposeColor(0x7590CAF9)
        val SearchAreaDashEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 10f), 0f)
        val CandidatePalette = listOf(
            ComposeColor(0x4D40C4FF),
            ComposeColor(0x4DFFCA28),
            ComposeColor(0x4D69F0AE),
            ComposeColor(0x4DCE93D8),
            ComposeColor(0x4DFF8A65),
            ComposeColor(0x4D80DEEA),
        )
        val CandidateLabelBackground = ComposeColor(0xCC12161C)
        val CandidateLabelTextStyle = TextStyle(
            color = ComposeColor.White,
            fontSize = 11.sp,
            fontFamily = FontFamily.SansSerif,
            fontWeight = FontWeight.Medium,
        )
    }
}
