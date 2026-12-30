/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.ui.compose.overlay

import android.graphics.Bitmap
import android.graphics.Paint as AndroidPaint
import android.graphics.Path as AndroidPath
import android.graphics.PathMeasure
import android.graphics.Rect as AndroidRect
import android.graphics.Typeface
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path as ComposePath
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import io.github.vibhor1102.macrion.core.base.gesture.SwipeNode
import io.github.vibhor1102.macrion.core.base.gesture.SwipePoint
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * Opt-in gate for compiled overlay geometry, gradient, badge-metric, and bitmap-wrapper caching.
 * Defaults to false so production behavior is unchanged until explicitly enabled.
 */
object OverlayRenderCacheConfig {
    @Volatile
    var enabled: Boolean = false
}

/** Optional counters for unit tests and controlled equal-work benchmarks. */
internal class OverlayRenderStats {
    var swipeBuilds: Long = 0L
    var swipeHits: Long = 0L
    var glowBuilds: Long = 0L
    var glowHits: Long = 0L
    var badgeMetricBuilds: Long = 0L
    var badgeMetricHits: Long = 0L
    var typefaceLookups: Long = 0L
    var imageBitmapWraps: Long = 0L
    var imageBitmapHits: Long = 0L
    var textConditionPaintBuilds: Long = 0L
    var verticalGradientBuilds: Long = 0L
    var verticalGradientHits: Long = 0L

    fun reset() {
        swipeBuilds = 0L
        swipeHits = 0L
        glowBuilds = 0L
        glowHits = 0L
        badgeMetricBuilds = 0L
        badgeMetricHits = 0L
        typefaceLookups = 0L
        imageBitmapWraps = 0L
        imageBitmapHits = 0L
        textConditionPaintBuilds = 0L
        verticalGradientBuilds = 0L
        verticalGradientHits = 0L
    }
}

internal class CompiledSwipeGeometry(
    val composePath: ComposePath,
    private val measure: PathMeasure,
    val length: Float,
) {
    private val posScratch = FloatArray(2)

    fun samplePosition(progress: Float): Offset? {
        if (length <= 0f) return null
        val distance = length * progress.coerceIn(0f, 1f)
        if (!measure.getPosTan(distance, posScratch, null)) return null
        return Offset(posScratch[0], posScratch[1])
    }
}

private data class SwipePathSnapshot(
    val isCurved: Boolean,
    val nodes: List<SwipeNode>,
)

private data class SwipeGeometryKey(
    val fromX: Float,
    val fromY: Float,
    val toX: Float,
    val toY: Float,
    val path: SwipePathSnapshot?,
    val previewTrace: List<SwipePoint>?,
)

private data class RadialGlowKey(
    val cx: Float,
    val cy: Float,
    val radius: Float,
    val colorArgb: Int,
)

private data class VerticalGradientKey(
    val startY: Float,
    val endY: Float,
)

private data class BadgeTextMetricsKey(
    val order: Int,
    val isFocused: Boolean,
    val baseTextSizePx: Float,
    val availableWidthPx: Float,
)

internal class BadgeTextMetrics(
    val text: String,
    val textSizePx: Float,
    val baselineOffsetY: Float,
)

/**
 * Per-overlay main-thread render cache for [ItemBriefCanvas], action indicators, and condition
 * preview indicators. Cleared/collected naturally when the composable leaves composition.
 */
internal class OverlayDrawFrameCache(
    val stats: OverlayRenderStats? = null,
) {
    private val swipeCache = boundedLruMap<SwipeGeometryKey, CompiledSwipeGeometry>(MAX_SWIPE_ENTRIES)
    private val radialGlowCache = boundedLruMap<RadialGlowKey, Brush>(MAX_GLOW_ENTRIES)
    private val verticalGradientCache = boundedLruMap<VerticalGradientKey, Brush>(MAX_GRADIENT_ENTRIES)
    private val badgeMetricsCache = boundedLruMap<BadgeTextMetricsKey, BadgeTextMetrics>(MAX_BADGE_METRIC_ENTRIES)
    private val imageBitmapCache = WeakHashMap<Bitmap, WeakReference<ImageBitmap>>()

    private var focusedBadgePaint: AndroidPaint? = null
    private var unfocusedBadgePaint: AndroidPaint? = null
    private var focusedMeasurePaint: AndroidPaint? = null
    private var unfocusedMeasurePaint: AndroidPaint? = null
    private var cachedTextConditionPaint: AndroidPaint? = null
    private var cachedTextConditionBounds: AndroidRect? = null

    val badgeCutoutPath: ComposePath = ComposePath()
    val conditionHolePath: ComposePath = ComposePath()

    fun getOrCompileSwipe(
        description: SwipeDescription,
        from: Offset,
        to: Offset,
    ): CompiledSwipeGeometry {
        val key = SwipeGeometryKey(
            fromX = from.x,
            fromY = from.y,
            toX = to.x,
            toY = to.y,
            path = description.path?.let { SwipePathSnapshot(it.isCurved, it.nodes.toList()) },
            previewTrace = description.previewTrace?.takeIf { it.size >= 2 }?.toList(),
        )
        swipeCache[key]?.let {
            stats?.let { s -> s.swipeHits++ }
            return it
        }

        val androidPath = buildSwipeAndroidPath(description, from, to)
        val pathMeasure = PathMeasure(androidPath, false)
        val compiled = CompiledSwipeGeometry(
            composePath = androidPath.asComposePath(),
            measure = pathMeasure,
            length = pathMeasure.length,
        )
        swipeCache[key] = compiled
        stats?.let { s -> s.swipeBuilds++ }
        return compiled
    }

    fun getOrCreateRadialGlow(
        center: Offset,
        radius: Float,
        backgroundColor: Color,
    ): Brush {
        val key = RadialGlowKey(
            cx = center.x,
            cy = center.y,
            radius = radius,
            colorArgb = backgroundColor.toArgb(),
        )
        radialGlowCache[key]?.let {
            stats?.let { s -> s.glowHits++ }
            return it
        }

        val brush = Brush.radialGradient(
            colors = listOf(backgroundColor, Color.Transparent),
            center = center,
            radius = radius,
        )
        radialGlowCache[key] = brush
        stats?.let { s -> s.glowBuilds++ }
        return brush
    }

    fun getOrCreateTextVerticalGradient(startY: Float, endY: Float): Brush {
        val key = VerticalGradientKey(startY, endY)
        verticalGradientCache[key]?.let {
            stats?.let { s -> s.verticalGradientHits++ }
            return it
        }

        val brush = Brush.verticalGradient(
            colors = TEXT_CONDITION_GRADIENT_COLORS,
            startY = startY,
            endY = endY,
        )
        verticalGradientCache[key] = brush
        stats?.let { s -> s.verticalGradientBuilds++ }
        return brush
    }

    fun getOrWrapImageBitmap(bitmap: Bitmap): ImageBitmap {
        if (!bitmap.isRecycled) {
            imageBitmapCache[bitmap]?.get()?.let {
                stats?.let { s -> s.imageBitmapHits++ }
                return it
            }
        }
        if (imageBitmapCache.size >= MAX_IMAGE_BITMAP_ENTRIES) {
            val iterator = imageBitmapCache.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.value.get() == null || entry.key.isRecycled) {
                    iterator.remove()
                }
            }
            if (imageBitmapCache.size >= MAX_IMAGE_BITMAP_ENTRIES) {
                imageBitmapCache.clear()
            }
        }
        val wrapped = bitmap.asImageBitmap()
        if (!bitmap.isRecycled) {
            imageBitmapCache[bitmap] = WeakReference(wrapped)
        }
        stats?.let { s -> s.imageBitmapWraps++ }
        return wrapped
    }

    fun getBadgePaint(isFocused: Boolean, colorArgb: Int, textSizePx: Float): AndroidPaint {
        val paint = if (isFocused) {
            focusedBadgePaint ?: createBadgePaint(bold = true).also { focusedBadgePaint = it }
        } else {
            unfocusedBadgePaint ?: createBadgePaint(bold = false).also { unfocusedBadgePaint = it }
        }
        paint.textSize = textSizePx
        paint.color = colorArgb
        return paint
    }

    private fun getMeasureBadgePaint(isFocused: Boolean): AndroidPaint =
        if (isFocused) {
            focusedMeasurePaint ?: createBadgePaint(bold = true, countLookup = false).also { focusedMeasurePaint = it }
        } else {
            unfocusedMeasurePaint ?: createBadgePaint(bold = false, countLookup = false).also { unfocusedMeasurePaint = it }
        }

    fun getOrMeasureBadgeText(
        order: Int,
        isFocused: Boolean,
        baseTextSizePx: Float,
        availableWidthPx: Float,
    ): BadgeTextMetrics {
        val key = BadgeTextMetricsKey(order, isFocused, baseTextSizePx, availableWidthPx)
        badgeMetricsCache[key]?.let {
            stats?.let { s -> s.badgeMetricHits++ }
            return it
        }

        val text = order.toString()
        val paint = getMeasureBadgePaint(isFocused)
        paint.textSize = baseTextSizePx
        val measuredWidth = paint.measureText(text)
        val finalSize = if (measuredWidth > availableWidthPx && measuredWidth > 0f) {
            baseTextSizePx * (availableWidthPx / measuredWidth)
        } else {
            baseTextSizePx
        }
        paint.textSize = finalSize
        val baselineOffsetY = -(paint.ascent() + paint.descent()) / 2f
        val metrics = BadgeTextMetrics(
            text = text,
            textSizePx = finalSize,
            baselineOffsetY = baselineOffsetY,
        )
        badgeMetricsCache[key] = metrics
        stats?.let { s -> s.badgeMetricBuilds++ }
        return metrics
    }

    fun getTextConditionPaint(): AndroidPaint =
        cachedTextConditionPaint ?: AndroidPaint().apply {
            isAntiAlias = true
            color = android.graphics.Color.WHITE
            textAlign = AndroidPaint.Align.CENTER
            textSize = 48f
        }.also {
            cachedTextConditionPaint = it
            stats?.let { s -> s.textConditionPaintBuilds++ }
        }

    fun getTextConditionBounds(): AndroidRect =
        cachedTextConditionBounds ?: AndroidRect().also { cachedTextConditionBounds = it }

    fun clear() {
        swipeCache.clear()
        radialGlowCache.clear()
        verticalGradientCache.clear()
        badgeMetricsCache.clear()
        imageBitmapCache.clear()
        badgeCutoutPath.reset()
        conditionHolePath.reset()
        focusedBadgePaint = null
        unfocusedBadgePaint = null
        focusedMeasurePaint = null
        unfocusedMeasurePaint = null
        cachedTextConditionPaint = null
        cachedTextConditionBounds = null
    }

    private fun createBadgePaint(bold: Boolean, countLookup: Boolean = true): AndroidPaint {
        val typeface = if (bold) cachedBoldTypeface else cachedNormalTypeface
        if (countLookup) stats?.let { s -> s.typefaceLookups++ }
        return AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
            textAlign = AndroidPaint.Align.CENTER
            this.typeface = typeface
            style = AndroidPaint.Style.FILL
        }
    }

    companion object {
        private const val MAX_SWIPE_ENTRIES = 32
        private const val MAX_GLOW_ENTRIES = 64
        private const val MAX_GRADIENT_ENTRIES = 16
        private const val MAX_BADGE_METRIC_ENTRIES = 128
        private const val MAX_IMAGE_BITMAP_ENTRIES = 32

        private val TEXT_CONDITION_GRADIENT_COLORS = listOf(
            Color.Transparent,
            Color(0xA0, 0x00, 0x00, 0x00),
            Color.Transparent,
        )

        private val cachedBoldTypeface: Typeface by lazy {
            Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        private val cachedNormalTypeface: Typeface by lazy {
            Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
    }
}

internal fun buildSwipeAndroidPath(
    description: SwipeDescription,
    from: Offset,
    to: Offset,
): AndroidPath =
    description.previewTrace?.takeIf { it.size >= 2 }?.let { trace ->
        AndroidPath().apply {
            moveTo(trace.first().x, trace.first().y)
            for (index in 1 until trace.size) {
                lineTo(trace[index].x, trace[index].y)
            }
        }
    } ?: description.path?.toAndroidPath() ?: AndroidPath().apply {
        moveTo(from.x, from.y)
        lineTo(to.x, to.y)
    }

private fun <K, V> boundedLruMap(maxEntries: Int): LinkedHashMap<K, V> =
    object : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean =
            size > maxEntries
    }
