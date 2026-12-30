/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.feature.smart.debugging.ui.view

import android.graphics.Rect
import android.view.View
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import kotlin.math.roundToInt

/**
 * Opt-in gate for [DebugOverlayView] structural equality skip, bounded OCR pill text-layout cache,
 * and zero-alloc pre-draw readout bounds tracking. Defaults to false so production behavior is
 * unchanged until explicitly enabled.
 */
object DebugOverlayCacheConfig {
    @Volatile
    var enabled: Boolean = false
}

/** Optional counters for unit tests and controlled equal-work benchmarks. */
internal class DebugOverlayCacheStats {
    var resultUpdatesApplied: Long = 0L
    var resultUpdatesSkipped: Long = 0L
    var labelMeasureCalls: Long = 0L
    var labelCacheHits: Long = 0L
    var preDrawRectUpdates: Long = 0L
    var preDrawRectSkips: Long = 0L

    fun reset() {
        resultUpdatesApplied = 0L
        resultUpdatesSkipped = 0L
        labelMeasureCalls = 0L
        labelCacheHits = 0L
        preDrawRectUpdates = 0L
        preDrawRectSkips = 0L
    }
}

private data class CandidateLabelCacheKey(
    val text: String,
    val confidencePercent: Int,
    val maxTextWidthPx: Int,
)

/**
 * Bounded LRU cache of measured OCR candidate pill layouts so recurring or unchanged labels skip
 * full paragraph shaping across live debugging frames.
 */
internal class OcrCandidateLabelCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    val stats: DebugOverlayCacheStats? = null,
) {
    private var boundMeasurer: TextMeasurer? = null
    private var boundStyle: TextStyle? = null

    private val entries = object : LinkedHashMap<CandidateLabelCacheKey, TextLayoutResult>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CandidateLabelCacheKey, TextLayoutResult>?): Boolean =
            size > maxEntries
    }

    fun getOrMeasure(
        textMeasurer: TextMeasurer,
        text: String,
        recognitionConfidence: Double,
        style: TextStyle,
        maxTextWidthPx: Int,
    ): TextLayoutResult {
        if (boundMeasurer !== textMeasurer || boundStyle != style) {
            entries.clear()
            boundMeasurer = textMeasurer
            boundStyle = style
        }

        val confPct = (recognitionConfidence * 100.0).roundToInt().coerceIn(0, 100)
        val key = CandidateLabelCacheKey(text, confPct, maxTextWidthPx)
        entries[key]?.let {
            stats?.let { s -> s.labelCacheHits++ }
            return it
        }

        val measured = textMeasurer.measure(
            text = "\"$text\" · $confPct%",
            style = style,
            maxLines = 1,
            constraints = Constraints(maxWidth = maxTextWidthPx),
        )
        entries[key] = measured
        stats?.let { s -> s.labelMeasureCalls++ }
        return measured
    }

    fun size(): Int = entries.size

    fun clear() {
        entries.clear()
        boundMeasurer = null
        boundStyle = null
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 64
    }
}

/**
 * Reuses a single screen-location buffer and only reports a new [Rect] when coordinates actually
 * change, avoiding per-frame allocations inside `ViewTreeObserver.OnPreDrawListener`.
 */
internal class ZeroAllocScreenRectTracker(
    private val stats: DebugOverlayCacheStats? = null,
) {
    private val locationScratch = IntArray(2)
    private var hasValue = false
    private var lastLeft = 0
    private var lastTop = 0
    private var lastRight = 0
    private var lastBottom = 0

    fun updateIfChanged(
        hostView: View,
        boundsInRoot: ComposeRect?,
        onChanged: (Rect?) -> Unit,
    ) {
        if (boundsInRoot == null) {
            if (hasValue) {
                hasValue = false
                stats?.let { s -> s.preDrawRectUpdates++ }
                onChanged(null)
            } else {
                stats?.let { s -> s.preDrawRectSkips++ }
            }
            return
        }

        hostView.getLocationOnScreen(locationScratch)
        val left = (locationScratch[0] + boundsInRoot.left).toInt()
        val top = (locationScratch[1] + boundsInRoot.top).toInt()
        val right = (locationScratch[0] + boundsInRoot.right).toInt()
        val bottom = (locationScratch[1] + boundsInRoot.bottom).toInt()

        if (hasValue && left == lastLeft && top == lastTop && right == lastRight && bottom == lastBottom) {
            stats?.let { s -> s.preDrawRectSkips++ }
            return
        }

        hasValue = true
        lastLeft = left
        lastTop = top
        lastRight = right
        lastBottom = bottom
        stats?.let { s -> s.preDrawRectUpdates++ }
        onChanged(Rect(left, top, right, bottom))
    }
}
