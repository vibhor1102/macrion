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
    private val labelCache = OcrCandidateLabelCache()

    fun setShowOcrBoxes(show: Boolean) {
        isOcrBoxesVisible = show
    }

    fun setResults(newResults: List<ScreenConditionResultUiState>) {
        val mapped = mapResultsForDisplay(newResults)
        if (DebugOverlayCacheConfig.enabled && mapped == displayedResults) return
        displayedResults = mapped
    }

    fun clear() {
        displayedResults = emptyList()
        labelCache.clear()
    }

    override fun onDetachedFromWindow() {
        labelCache.clear()
        super.onDetachedFromWindow()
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
            searchArea = searchArea,
            candidates = labeledCandidates,
            textMeasurer = textMeasurer,
        )
    }

    private fun DrawScope.drawOutsideCandidateLabels(
        region: LabelRegion,
        searchArea: Rect,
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

        val measuredPills = candidates.map { (index, candidate) ->
            val measured = if (DebugOverlayCacheConfig.enabled) {
                labelCache.getOrMeasure(
                    textMeasurer = textMeasurer,
                    text = candidate.text,
                    recognitionConfidence = candidate.recognitionConfidence,
                    style = CandidateLabelTextStyle,
                    maxTextWidthPx = maxTextWidth,
                )
            } else {
                textMeasurer.measure(
                    text = buildCandidateLabel(candidate),
                    style = CandidateLabelTextStyle,
                    maxLines = 1,
                    constraints = Constraints(maxWidth = maxTextWidth),
                )
            }
            val pillWidth = (measured.size.width + pillPadStart + pillPadEnd + dotRadius * 2f + dotGap)
                .coerceAtMost(maxRegionWidth)
            val pillHeight = measured.size.height + pillPadY * 2f
            MeasuredPill(index = index, measured = measured, width = pillWidth, height = pillHeight)
        }

        val placements = computeOutsideLabelPlacements(
            region = region,
            searchArea = searchArea,
            pillSizes = measuredPills.map { LabelPillSize(it.width, it.height) },
            itemGapX = itemGapX,
            itemGapY = itemGapY,
        )

        placements.forEachIndexed { placementIndex, placement ->
            val pill = measuredPills[placementIndex]
            val dotColor = CandidatePalette[pill.index % CandidatePalette.size].copy(alpha = 0.95f)
            drawRoundRect(
                color = CandidateLabelBackground,
                topLeft = Offset(placement.left, placement.top),
                size = Size(pill.width, pill.height),
                cornerRadius = CornerRadius(pillRadius, pillRadius),
            )
            drawCircle(
                color = dotColor,
                radius = dotRadius,
                center = Offset(placement.left + pillPadStart + dotRadius, placement.top + pill.height / 2f),
            )
            drawText(
                textLayoutResult = pill.measured,
                topLeft = Offset(placement.left + pillPadStart + dotRadius * 2f + dotGap, placement.top + pillPadY),
            )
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

    private data class MeasuredPill(
        val index: Int,
        val measured: androidx.compose.ui.text.TextLayoutResult,
        val width: Float,
        val height: Float,
    )

    internal enum class LabelSide {
        BELOW,
        ABOVE,
        RIGHT,
        LEFT,
    }

    internal data class LabelRegion(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val side: LabelSide,
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    internal data class LabelPillSize(
        val width: Float,
        val height: Float,
    )

    internal data class LabelPillPlacement(
        val left: Float,
        val top: Float,
    )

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
                side = LabelSide.BELOW,
            )
            val above = LabelRegion(
                left = outerPad,
                top = outerPad,
                right = canvasWidth - outerPad,
                bottom = searchArea.top - searchGap,
                side = LabelSide.ABOVE,
            )
            val right = LabelRegion(
                left = searchArea.right + searchGap,
                top = outerPad,
                right = canvasWidth - outerPad,
                bottom = canvasHeight - outerPad,
                side = LabelSide.RIGHT,
            )
            val left = LabelRegion(
                left = outerPad,
                top = outerPad,
                right = searchArea.left - searchGap,
                bottom = canvasHeight - outerPad,
                side = LabelSide.LEFT,
            )

            return listOf(below, above, right, left)
                .filter { it.width >= minWidth && it.height >= minHeight }
                .maxByOrNull { it.width * it.height }
        }

        /**
         * Position candidate label pills inside [region] so the stack hugs [searchArea]'s adjacent
         * edge (e.g. bottom-aligned directly above [searchArea] for [LabelSide.ABOVE]) rather than
         * floating at the top edge of the screen.
         */
        internal fun computeOutsideLabelPlacements(
            region: LabelRegion,
            searchArea: Rect?,
            pillSizes: List<LabelPillSize>,
            itemGapX: Float,
            itemGapY: Float,
        ): List<LabelPillPlacement> {
            if (pillSizes.isEmpty() || region.width <= 0f || region.height <= 0f) return emptyList()

            data class PackedPill(val xOffset: Float, val width: Float, val height: Float)
            data class PackedRow(val pills: MutableList<PackedPill>, var totalWidth: Float, var height: Float)

            val rows = mutableListOf<PackedRow>()
            var currentRow = PackedRow(mutableListOf(), 0f, 0f)
            var accumulatedHeight = 0f

            for (pill in pillSizes) {
                val cappedWidth = pill.width.coerceAtMost(region.width)
                val needsWrap = currentRow.pills.isNotEmpty() &&
                    currentRow.totalWidth + itemGapX + cappedWidth > region.width
                if (needsWrap) {
                    val nextTotalHeight = accumulatedHeight + currentRow.height + itemGapY + pill.height
                    if (nextTotalHeight > region.height) break
                    rows.add(currentRow)
                    accumulatedHeight += currentRow.height + itemGapY
                    currentRow = PackedRow(mutableListOf(), 0f, 0f)
                } else if (currentRow.pills.isEmpty() && accumulatedHeight + pill.height > region.height) {
                    break
                }

                val xOffset = if (currentRow.pills.isEmpty()) 0f else currentRow.totalWidth + itemGapX
                currentRow.pills.add(PackedPill(xOffset, cappedWidth, pill.height))
                currentRow.totalWidth = xOffset + cappedWidth
                currentRow.height = maxOf(currentRow.height, pill.height)
            }
            if (currentRow.pills.isNotEmpty() && accumulatedHeight + currentRow.height <= region.height) {
                rows.add(currentRow)
            }
            if (rows.isEmpty()) return emptyList()

            val totalHeight = rows.sumOf { it.height.toDouble() }.toFloat() +
                itemGapY * (rows.size - 1).coerceAtLeast(0)

            var cursorY = when (region.side) {
                LabelSide.BELOW -> region.top
                LabelSide.ABOVE -> (region.bottom - totalHeight).coerceAtLeast(region.top)
                LabelSide.LEFT, LabelSide.RIGHT -> {
                    val anchorCenterY = searchArea?.exactCenterY() ?: ((region.top + region.bottom) / 2f)
                    val maxTop = (region.bottom - totalHeight).coerceAtLeast(region.top)
                    (anchorCenterY - totalHeight / 2f).coerceIn(region.top, maxTop)
                }
            }

            val placements = ArrayList<LabelPillPlacement>(rows.sumOf { it.pills.size })
            for (row in rows) {
                val rowStartX = when (region.side) {
                    LabelSide.LEFT -> (region.right - row.totalWidth).coerceAtLeast(region.left)
                    LabelSide.RIGHT -> region.left
                    LabelSide.ABOVE, LabelSide.BELOW -> {
                        val anchorX = searchArea?.left?.toFloat() ?: region.left
                        val maxLeft = (region.right - row.totalWidth).coerceAtLeast(region.left)
                        anchorX.coerceIn(region.left, maxLeft)
                    }
                }
                for (pill in row.pills) {
                    placements.add(LabelPillPlacement(left = rowStartX + pill.xOffset, top = cursorY))
                }
                cursorY += row.height + itemGapY
            }
            return placements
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
