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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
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
        displayedResults = newResults.mapNotNull { result ->
            val hasPrimaryBounds = result.positive || (result.coordinates.width() > 0 && result.coordinates.height() > 0)
            val hasOcrDetails = result.searchArea != null || result.ocrCandidates.isNotEmpty()
            if (!hasPrimaryBounds && !hasOcrDetails) {
                return@mapNotNull null
            }
            DisplayedResult(
                positive = result.positive,
                bounds = if (hasPrimaryBounds) {
                    Rect(
                        result.coordinates.left - CONDITION_BORDERS_MARGIN_PX,
                        result.coordinates.top - CONDITION_BORDERS_MARGIN_PX,
                        result.coordinates.right + CONDITION_BORDERS_MARGIN_PX,
                        result.coordinates.bottom + CONDITION_BORDERS_MARGIN_PX,
                    )
                } else null,
                searchArea = result.searchArea,
                ocrCandidates = result.ocrCandidates,
            )
        }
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
                if (inspectOcr) {
                    result.searchArea?.let { area ->
                        drawRect(
                            color = SearchAreaStrokeColor,
                            topLeft = Offset(area.left.toFloat(), area.top.toFloat()),
                            size = Size(area.width().toFloat(), area.height().toFloat()),
                            style = Stroke(
                                width = SEARCH_AREA_WIDTH_PX,
                                pathEffect = SearchAreaDashEffect,
                            ),
                        )
                    }

                    val pillPadX = 6.dp.toPx()
                    val pillPadY = 2.dp.toPx()
                    val pillGap = 4.dp.toPx()
                    val pillRadius = 4.dp.toPx()

                    result.ocrCandidates.forEach { candidate ->
                        val box = candidate.bounds
                        if (box.width() > 0 && box.height() > 0) {
                            val strokeColor = if (candidate.matchScore > 0.0) {
                                CandidateMatchedStrokeColor
                            } else {
                                CandidateStrokeColor
                            }
                            drawRect(
                                color = strokeColor,
                                topLeft = Offset(box.left.toFloat(), box.top.toFloat()),
                                size = Size(box.width().toFloat(), box.height().toFloat()),
                                style = Stroke(width = CANDIDATE_OUTLINE_WIDTH_PX),
                            )

                            val labelText = buildCandidateLabel(candidate)
                            val measured = textMeasurer.measure(
                                text = labelText,
                                style = CandidateLabelTextStyle,
                            )
                            val pillWidth = measured.size.width + pillPadX * 2f
                            val pillHeight = measured.size.height + pillPadY * 2f
                            val maxX = (size.width - pillWidth).coerceAtLeast(0f)
                            val labelX = box.left.toFloat().coerceIn(0f, maxX)
                            val preferredTop = box.top - pillHeight - pillGap
                            val labelY = if (preferredTop >= 0f) {
                                preferredTop
                            } else {
                                (box.bottom + pillGap).coerceAtMost((size.height - pillHeight).coerceAtLeast(0f))
                            }

                            drawRoundRect(
                                color = CandidateLabelBackground,
                                topLeft = Offset(labelX, labelY),
                                size = Size(pillWidth, pillHeight),
                                cornerRadius = CornerRadius(pillRadius, pillRadius),
                            )
                            drawText(
                                textLayoutResult = measured,
                                topLeft = Offset(labelX + pillPadX, labelY + pillPadY),
                            )
                        }
                    }
                }

                result.bounds?.let { bounds ->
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

    private fun buildCandidateLabel(candidate: OcrCandidateUiState): String {
        val textPreview = if (candidate.text.isEmpty()) "(empty)" else "\"${candidate.text}\""
        val confPct = (candidate.recognitionConfidence * 100.0).roundToInt().coerceIn(0, 100)
        return "$textPreview · $confPct%"
    }

    private data class DisplayedResult(
        val positive: Boolean,
        val bounds: Rect?,
        val searchArea: Rect? = null,
        val ocrCandidates: List<OcrCandidateUiState> = emptyList(),
    )

    private companion object {
        const val CONDITION_BORDERS_MARGIN_PX = 20
        const val OUTLINE_WIDTH_PX = 10f
        const val CANDIDATE_OUTLINE_WIDTH_PX = 3f
        const val SEARCH_AREA_WIDTH_PX = 3f
        val SearchAreaStrokeColor = ComposeColor(0xB390CAF9)
        val SearchAreaDashEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f), 0f)
        val CandidateStrokeColor = ComposeColor(0xFFFFC107)
        val CandidateMatchedStrokeColor = ComposeColor(0xFF40C4FF)
        val CandidateLabelBackground = ComposeColor(0xCC121212)
        val CandidateLabelTextStyle = TextStyle(
            color = ComposeColor.White,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
        )
    }
}
