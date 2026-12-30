/* SPDX-License-Identifier: GPL-3.0-or-later */
package io.github.vibhor1102.macrion.core.ui.compose.overlay

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.PointF
import android.graphics.Rect
import android.os.Build
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.vibhor1102.macrion.core.base.gesture.SwipePoint
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ImageConditionBriefRenderingType
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ImageConditionDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.NumberedActionPreview
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.TextConditionDescription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OverlayRenderCacheBenchmarkTest {

    private val width = 360
    private val height = 640
    private val displayConfig = DisplayConfig(Point(width, height), Configuration.ORIENTATION_PORTRAIT, 0, emptyMap())

    @Test
    fun cachedActionAndBadgeRenderingMatchesBaselinePixels() {
        val patch = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.CYAN)
        }
        val swipeTrace = listOf(
            SwipePoint(60f, 120f),
            SwipePoint(140f, 200f),
            SwipePoint(220f, 260f),
            SwipePoint(280f, 420f),
        )
        val previews = listOf(
            NumberedActionPreview(1, ClickDescription(position = PointF(100f, 160f), imageConditionBitmap = patch)),
            NumberedActionPreview(2, SwipeDescription(from = PointF(60f, 120f), to = PointF(280f, 420f), previewTrace = swipeTrace)),
            NumberedActionPreview(3, ClickDescription(position = PointF(240f, 300f))),
        )
        val badges = listOf(
            ActionNumberBadge(1, Offset(100f, 130f), isFocused = true),
            ActionNumberBadge(2, Offset(60f, 90f), isFocused = false),
            ActionNumberBadge(12, Offset(240f, 270f), isFocused = true),
        )

        val baseline = renderBitmap {
            drawScene(previews, badges, progress = 0.45f, scale = 0.85f, cache = null)
        }
        val cache = OverlayDrawFrameCache(OverlayRenderStats())
        val cachedFirst = renderBitmap {
            drawScene(previews, badges, progress = 0.45f, scale = 0.85f, cache = cache)
        }
        val cachedSecond = renderBitmap {
            drawScene(previews, badges, progress = 0.45f, scale = 0.85f, cache = cache)
        }

        assertBitmapEquals(baseline, cachedFirst, "first cached frame")
        assertBitmapEquals(baseline, cachedSecond, "warm cached frame")
        cache.clear()
    }

    @Test
    fun cachedConditionIndicatorsMatchBaselinePixels() {
        val patch = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.GREEN)
        }
        val imageDesc = ImageConditionDescription(
            conditionBitmap = patch,
            conditionDetectionType = ImageConditionBriefRenderingType.AREA,
            conditionPosition = Rect(50, 80, 62, 92),
            conditionDetectionArea = Rect(40, 70, 120, 150),
        )
        val textDesc = TextConditionDescription(
            conditionText = "Start",
            conditionDetectionArea = Rect(40, 200, 260, 280),
        )

        val baseline = renderBitmap {
            drawImageConditionIndicator(imageDesc, displayConfig, 4f, 6f, Color.White, Color(0x88000000), cache = null)
            drawTextConditionIndicator(textDesc, 4f, 6f, Color.Yellow, Color(0x44000000), cache = null)
        }
        val cache = OverlayDrawFrameCache(OverlayRenderStats())
        val cached = renderBitmap {
            drawImageConditionIndicator(imageDesc, displayConfig, 4f, 6f, Color.White, Color(0x88000000), cache = cache)
            drawTextConditionIndicator(textDesc, 4f, 6f, Color.Yellow, Color(0x44000000), cache = cache)
        }

        assertBitmapEquals(baseline, cached, "condition indicators")
        cache.clear()
    }

    @Test
    fun mutatingPointFInPlaceInvalidatesCompiledSwipeKey() {
        val from = PointF(10f, 10f)
        val to = PointF(110f, 10f)
        val description = SwipeDescription(from = from, to = to)
        val stats = OverlayRenderStats()
        val cache = OverlayDrawFrameCache(stats)

        val first = cache.getOrCompileSwipe(description, Offset(from.x, from.y), Offset(to.x, to.y))
        val firstSample = first.samplePosition(0.5f)
        assertEquals(60f, firstSample!!.x, 0.5f)

        // Mutate PointF in place and pass updated offsets.
        to.set(210f, 10f)
        val second = cache.getOrCompileSwipe(description, Offset(from.x, from.y), Offset(to.x, to.y))
        val secondSample = second.samplePosition(0.5f)
        assertEquals(110f, secondSample!!.x, 0.5f)
        assertNotEquals(first, second)
        assertEquals(2L, stats.swipeBuilds)
        assertEquals(0L, stats.swipeHits)
    }

    @Test
    fun benchmark600AnimatedCarouselFramesBaselineVsCached() {
        val patch = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.MAGENTA)
        }
        val curvedTrace = (0..24).map { i ->
            val t = i / 24f
            SwipePoint(40f + 260f * t, 120f + 360f * t * t)
        }
        val previews = listOf(
            NumberedActionPreview(1, ClickDescription(position = PointF(80f, 140f), imageConditionBitmap = patch)),
            NumberedActionPreview(2, ClickDescription(position = PointF(260f, 180f))),
            NumberedActionPreview(3, SwipeDescription(from = PointF(40f, 120f), to = PointF(300f, 480f), previewTrace = curvedTrace)),
            NumberedActionPreview(4, SwipeDescription(from = PointF(300f, 160f), to = PointF(60f, 520f))),
        )
        val badges = (1..6).map { i ->
            ActionNumberBadge(i, Offset(60f + i * 40f, 100f + i * 60f), isFocused = i == 3)
        }

        val target = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(target.asImageBitmap())
        val drawScope = CanvasDrawScope()
        val density = Density(2f)
        val size = Size(width.toFloat(), height.toFloat())

        val warmupFrames = 60
        val measuredFrames = 600

        // Warmup both paths.
        val warmupCache = OverlayDrawFrameCache()
        for (i in 0 until warmupFrames) {
            val p = (i % 60) / 60f
            val s = 0.75f + 0.25f * p
            drawScope.draw(density, LayoutDirection.Ltr, canvas, size) {
                drawScene(previews, badges, p, s, cache = null)
            }
            drawScope.draw(density, LayoutDirection.Ltr, canvas, size) {
                drawScene(previews, badges, p, s, cache = warmupCache)
            }
        }
        warmupCache.clear()

        // Interleaved alternating rounds (10 rounds x 60 frames = 600 frames per path) with stats disabled.
        val rounds = 10
        val framesPerRound = 60
        check(rounds * framesPerRound == measuredFrames)
        val timedCache = OverlayDrawFrameCache(stats = null)
        var baselineTotalNs = 0L
        var cachedTotalNs = 0L
        for (round in 0 until rounds) {
            val baseStart = System.nanoTime()
            for (i in 0 until framesPerRound) {
                val p = i / 60f
                val s = 0.75f + 0.25f * p
                drawScope.draw(density, LayoutDirection.Ltr, canvas, size) {
                    drawScene(previews, badges, p, s, cache = null)
                }
            }
            baselineTotalNs += System.nanoTime() - baseStart

            val cacheStart = System.nanoTime()
            for (i in 0 until framesPerRound) {
                val p = i / 60f
                val s = 0.75f + 0.25f * p
                drawScope.draw(density, LayoutDirection.Ltr, canvas, size) {
                    drawScene(previews, badges, p, s, cache = timedCache)
                }
            }
            cachedTotalNs += System.nanoTime() - cacheStart
        }
        timedCache.clear()

        // Separate untimed pass with op counters to verify exact reduction ratios.
        val stats = OverlayRenderStats()
        val cache = OverlayDrawFrameCache(stats)
        for (i in 0 until measuredFrames) {
            val p = (i % 60) / 60f
            val s = 0.75f + 0.25f * p
            drawScope.draw(density, LayoutDirection.Ltr, canvas, size) {
                drawScene(previews, badges, p, s, cache = cache)
            }
        }

        val baselinePerFrameUs = baselineTotalNs / 1_000.0 / measuredFrames
        val cachedPerFrameUs = cachedTotalNs / 1_000.0 / measuredFrames
        val speedup = baselinePerFrameUs / cachedPerFrameUs

        // Verify dramatic operation reduction across 600 frames.
        assertEquals(2L, stats.swipeBuilds)
        assertEquals(measuredFrames * 2L - 2L, stats.swipeHits)
        assertEquals(2L, stats.typefaceLookups)
        assertEquals(6L, stats.badgeMetricBuilds)
        assertEquals(measuredFrames * 6L - 6L, stats.badgeMetricHits)
        assertEquals(1L, stats.imageBitmapWraps)
        assertEquals(measuredFrames - 1L, stats.imageBitmapHits)
        assertTrue("Expected >0 glow hits", stats.glowHits > stats.glowBuilds * 100L)

        println(
            "OverlayRenderCache BENCHMARK (600 frames, 10 interleaved rounds, native Skia host): " +
                "baseline=${"%.1f".format(baselinePerFrameUs)}us/frame, " +
                "cached=${"%.1f".format(cachedPerFrameUs)}us/frame, " +
                "speedup=${"%.2f".format(speedup)}x | " +
                "swipeBuilds=${stats.swipeBuilds}/${measuredFrames * 2L}, " +
                "glowBuilds=${stats.glowBuilds}/${stats.glowBuilds + stats.glowHits}, " +
                "badgeMetricBuilds=${stats.badgeMetricBuilds}/${measuredFrames * 6L}, " +
                "typefaceLookups=${stats.typefaceLookups}/${measuredFrames * 6L}, " +
                "imageBitmapWraps=${stats.imageBitmapWraps}/$measuredFrames",
        )
        cache.clear()
    }

    private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawScene(
        previews: List<NumberedActionPreview>,
        badges: List<ActionNumberBadge>,
        progress: Float,
        scale: Float,
        cache: OverlayDrawFrameCache?,
    ) {
        for (preview in previews) {
            drawNumberedActionPreview(
                preview = preview,
                isFocused = preview.order == 3,
                animate = true,
                clickScale = scale,
                swipeProgress = progress,
                simultaneousTime = 0f,
                outerRadiusPx = 28f,
                innerRadiusPx = 6f,
                thicknessPx = 4f,
                primaryColor = Color.White,
                secondaryColor = Color.Cyan,
                innerColor = Color.White,
                backgroundColor = Color(0x88000000),
                cache = cache,
            )
        }
        for (badge in badges) {
            drawActionNumber(
                badge = badge,
                badgeColor = if (badge.isFocused) Color.White else Color.Gray,
                cache = cache,
            )
        }
    }

    private fun renderBitmap(block: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Unit): Bitmap {
        val target = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        CanvasDrawScope().draw(
            density = Density(2f),
            layoutDirection = LayoutDirection.Ltr,
            canvas = Canvas(target.asImageBitmap()),
            size = Size(width.toFloat(), height.toFloat()),
            block = block,
        )
        return target
    }

    private fun assertBitmapEquals(expected: Bitmap, actual: Bitmap, label: String) {
        assertEquals("$label width", expected.width, actual.width)
        assertEquals("$label height", expected.height, actual.height)
        for (y in 0 until expected.height) {
            for (x in 0 until expected.width) {
                assertEquals(
                    "$label pixel mismatch at ($x, $y)",
                    expected.getPixel(x, y),
                    actual.getPixel(x, y),
                )
            }
        }
    }
}
