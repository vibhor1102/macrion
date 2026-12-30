/*
 * Copyright (C) 2024 Kevin Buzeau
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
package io.github.vibhor1102.macrion.core.ui.compose.overlay

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.unit.dp

import io.github.vibhor1102.macrion.core.base.gesture.combinedStrokeEndTime
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import io.github.vibhor1102.macrion.core.ui.R
import io.github.vibhor1102.macrion.core.ui.views.itembrief.ItemBriefDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ClickDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ActionCarouselDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ColorConditionDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.DefaultDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.ImageConditionDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.PauseDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SplitDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.SwipeDescription
import io.github.vibhor1102.macrion.core.ui.views.itembrief.renderers.TextConditionDescription

import kotlin.math.max

/**
 * Pure Compose canvas rendering all automation action and condition visual indicators with
 * high-performance hardware-accelerated drawing and 60fps animations.
 */
@Composable
fun ItemBriefCanvas(
    description: ItemBriefDescription?,
    displayConfig: DisplayConfig,
    modifier: Modifier = Modifier,
    animate: Boolean = true,
    showTouchLocationsInPreview: Boolean = true,
    backgroundColor: Color = colorResource(R.color.overlayActionsBriefBackground),
    primaryColor: Color = colorResource(R.color.overlayViewPrimary),
    secondaryColor: Color = colorResource(R.color.overlayViewPrimary),
    innerColor: Color = colorResource(R.color.overlayViewPrimary),
    thicknessPx: Float = with(LocalDensity.current) { dimensionResource(R.dimen.overlay_click_selector_thickness).toPx() },
    outerRadiusPx: Float = with(LocalDensity.current) { dimensionResource(R.dimen.overlay_click_selector_radius).toPx() },
    innerRadiusPx: Float = with(LocalDensity.current) { dimensionResource(R.dimen.overlay_click_selector_inner_radius).toPx() },
    cornerRadiusPx: Float = with(LocalDensity.current) { 2.dp.toPx() },
) {
    val carouselDescription = description as? ActionCarouselDescription
    val labelAngles = remember(carouselDescription) {
        carouselDescription?.let(::calculateLabelAngles).orEmpty()
    }
    val animationDescription = carouselDescription?.let { carousel ->
        val focusedPreview = carousel.previews.firstOrNull { it.order == carousel.focusedOrder }?.description
        val fallbackSplit = carousel.focusedFallback as? SplitDescription
        if (focusedPreview is SplitDescription && fallbackSplit != null) {
            SplitDescription(focusedPreview.subDescriptions + fallbackSplit.subDescriptions)
        } else {
            focusedPreview ?: carousel.focusedFallback
        }
    } ?: description
    val animateTouchLocations = animate && (carouselDescription == null || showTouchLocationsInPreview)
    val clickScale = remember { Animatable(1f) }
    LaunchedEffect(animationDescription, animateTouchLocations) {
        val clickDescList = when (animationDescription) {
            is ClickDescription -> listOf(animationDescription)
            else -> emptyList()
        }
        if (!animateTouchLocations || clickDescList.isEmpty()) {
            clickScale.snapTo(1f)
            return@LaunchedEffect
        }
        val maxPressDuration = clickDescList.maxOfOrNull { it.pressDurationMs } ?: 1L
        val pressDurationMs = max(maxPressDuration, 1L)
        while (isActive) {
            clickScale.snapTo(1f)
            delay(250)
            clickScale.animateTo(
                targetValue = 0.75f,
                animationSpec = tween(
                    durationMillis = 250,
                    easing = FastOutSlowInEasing,
                ),
            )
            delay(pressDurationMs)
            clickScale.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = 250,
                    easing = FastOutSlowInEasing,
                ),
            )
            delay(500)
        }
    }

    val swipeProgress = remember { Animatable(0f) }
    LaunchedEffect(animationDescription, animateTouchLocations) {
        val swipeDescList = when (animationDescription) {
            is SwipeDescription -> listOf(animationDescription)
            else -> emptyList()
        }.filter { it.from != null && it.to != null }

        if (!animateTouchLocations || swipeDescList.isEmpty()) {
            swipeProgress.snapTo(0f)
            return@LaunchedEffect
        }
        val maxDuration = swipeDescList.maxOfOrNull { it.swipeDurationMs } ?: 250L
        val animDurationMs = maxDuration.toPreviewAnimationDuration(250)
        while (isActive) {
            swipeProgress.snapTo(0f)
            delay(250)
            swipeProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = animDurationMs,
                    easing = LinearEasing,
                ),
            )
            delay(500)
        }
    }

    val simultaneousTime = remember { Animatable(-1f) }
    LaunchedEffect(animationDescription, animateTouchLocations) {
        val endTime = (animationDescription as? SplitDescription)?.animationEndMs() ?: 0L
        if (!animateTouchLocations || endTime <= 0L) {
            simultaneousTime.snapTo(-1f)
            return@LaunchedEffect
        }
        while (isActive) {
            simultaneousTime.snapTo(-1f)
            delay(250)
            simultaneousTime.snapTo(0f)
            simultaneousTime.animateTo(endTime.toFloat(), tween(endTime.toInt(), easing = LinearEasing))
            delay(500)
        }
    }

    val pauseRotation = remember { Animatable(0f) }
    LaunchedEffect(animationDescription, animate) {
        if (!animate || animationDescription !is PauseDescription) {
            pauseRotation.snapTo(0f)
            return@LaunchedEffect
        }
        val animDurationMs = animationDescription.pauseDurationMs.toPreviewAnimationDuration(500)
        while (isActive) {
            pauseRotation.snapTo(0f)
            delay(250)
            pauseRotation.animateTo(
                targetValue = 360f,
                animationSpec = tween(
                    durationMillis = animDurationMs,
                    easing = LinearEasing,
                ),
            )
            delay(500)
        }
    }

    val cacheEnabled = OverlayRenderCacheConfig.enabled
    val drawCache = remember(cacheEnabled) { if (cacheEnabled) OverlayDrawFrameCache() else null }
    if (drawCache != null) {
        DisposableEffect(drawCache) {
            onDispose { drawCache.clear() }
        }
    }

    Canvas(modifier = modifier.fillMaxSize()) {
        val activeCache = if (OverlayRenderCacheConfig.enabled) drawCache else null
        when (description) {
            is ActionCarouselDescription -> {
                val badges = if (showTouchLocationsInPreview) {
                    buildList {
                        description.focusedFallback?.let { fallback ->
                            addAll(actionNumberBadges(fallback, description.focusedOrder, true,
                                animate, clickScale.value, simultaneousTime.value, outerRadiusPx, labelAngles))
                        }
                        description.previews.forEach { preview ->
                            addAll(actionNumberBadges(preview.description, preview.order,
                                preview.order == description.focusedOrder, animate && preview.order == description.focusedOrder,
                                clickScale.value, simultaneousTime.value, outerRadiusPx, labelAngles))
                        }
                    }
                } else emptyList()
                val distinctBadges = badges.distinctBy { it.order to it.center }
                // End crossing geometry at the badge stroke's centerline. The stroke covers
                // that join, while its inner half keeps paths out of the transparent center.
                val badgeCutouts = (activeCache?.badgeCutoutPath?.apply { rewind() } ?: Path()).apply {
                    distinctBadges.forEach { badge ->
                        val cutoutRadius = actionNumberBadgeRadius.toPx()
                        addOval(Rect(
                            badge.center.x - cutoutRadius, badge.center.y - cutoutRadius,
                            badge.center.x + cutoutRadius, badge.center.y + cutoutRadius,
                        ))
                    }
                }
                val drawCarouselActions: DrawScope.(IndicatorPass) -> Unit = { pass ->
                    when (val fallback = description.focusedFallback) {
                        is ClickDescription -> drawClickIndicator(
                            description = fallback,
                            showTouchLocation = showTouchLocationsInPreview,
                            scale = if (animate) clickScale.value else 1f,
                            outerRadiusPx = outerRadiusPx,
                            innerRadiusPx = innerRadiusPx,
                            thicknessPx = thicknessPx,
                            primaryColor = primaryColor,
                            innerColor = innerColor,
                            backgroundColor = backgroundColor,
                            pass = pass,
                            cache = activeCache,
                        )
                        is PauseDescription -> if (pass != IndicatorPass.BACKGROUND) drawPauseIndicator(
                            rotationDegrees = if (animate) pauseRotation.value else 0f,
                            outerRadiusPx = outerRadiusPx,
                            thicknessPx = thicknessPx,
                            primaryColor = primaryColor,
                            innerColor = innerColor,
                            backgroundColor = backgroundColor,
                            cache = activeCache,
                        )
                        is DefaultDescription -> if (pass != IndicatorPass.BACKGROUND) drawDefaultIndicator(
                            description = fallback,
                            outerRadiusPx = outerRadiusPx,
                            backgroundColor = backgroundColor,
                            cache = activeCache,
                        )
                        is SplitDescription -> fallback.subDescriptions.forEach { child ->
                            if (child is ClickDescription) drawClickIndicator(
                                description = child,
                                showTouchLocation = showTouchLocationsInPreview,
                                scale = if (animate && childProgress(simultaneousTime.value, child.startOffsetMs, child.pressDurationMs) != null) 0.75f else 1f,
                                outerRadiusPx = outerRadiusPx,
                                innerRadiusPx = innerRadiusPx,
                                thicknessPx = thicknessPx,
                                primaryColor = primaryColor,
                                innerColor = innerColor,
                                backgroundColor = backgroundColor,
                                pass = pass,
                                cache = activeCache,
                            )
                        }
                        else -> Unit
                    }
                    description.previews.filter { it.order != description.focusedOrder }.forEach { preview ->
                        drawNumberedActionPreview(
                            preview, false, false, clickScale.value, swipeProgress.value, simultaneousTime.value,
                            outerRadiusPx, innerRadiusPx, thicknessPx, primaryColor, secondaryColor, innerColor, backgroundColor,
                            showTouchLocations = showTouchLocationsInPreview,
                            pass = pass,
                            cache = activeCache,
                        )
                    }
                    description.previews.firstOrNull { it.order == description.focusedOrder }?.let { preview ->
                        drawNumberedActionPreview(
                            preview, true, animate, clickScale.value, swipeProgress.value, simultaneousTime.value,
                            outerRadiusPx, innerRadiusPx, thicknessPx, primaryColor, secondaryColor, innerColor, backgroundColor,
                            showTouchLocations = showTouchLocationsInPreview,
                            pass = pass,
                            cache = activeCache,
                        )
                    }
                }
                // The badge cuts only the visible geometry. Its transparent center still
                // receives the same background haze as the rest of the target.
                drawCarouselActions(IndicatorPass.BACKGROUND)
                clipPath(badgeCutouts, clipOp = ClipOp.Difference) {
                    drawCarouselActions(IndicatorPass.FOREGROUND)
                }
                distinctBadges.filterNot { it.isFocused }.forEach { drawActionNumber(it, innerColor.copy(alpha = 0.7f), activeCache) }
                distinctBadges.filter { it.isFocused }.forEach { drawActionNumber(it, innerColor, activeCache) }
            }

            is ClickDescription -> drawClickIndicator(
                description = description,
                scale = if (animate) clickScale.value else 1f,
                outerRadiusPx = outerRadiusPx,
                innerRadiusPx = innerRadiusPx,
                thicknessPx = thicknessPx,
                primaryColor = primaryColor,
                innerColor = innerColor,
                backgroundColor = backgroundColor,
                cache = activeCache,
            )

            is SwipeDescription -> drawSwipeIndicator(
                description = description,
                progress = if (animate) swipeProgress.value else null,
                outerRadiusPx = outerRadiusPx,
                innerRadiusPx = innerRadiusPx,
                thicknessPx = thicknessPx,
                primaryColor = primaryColor,
                secondaryColor = secondaryColor,
                innerColor = innerColor,
                backgroundColor = backgroundColor,
                cache = activeCache,
            )

            is SplitDescription -> {
                description.subDescriptions.forEach { subDesc ->
                    when (subDesc) {
                        is SwipeDescription -> drawSwipeIndicator(
                            description = subDesc,
                            progress = if (animate) childProgress(simultaneousTime.value, subDesc.startOffsetMs, subDesc.swipeDurationMs) else null,
                            outerRadiusPx = outerRadiusPx,
                            innerRadiusPx = innerRadiusPx,
                            thicknessPx = thicknessPx,
                            primaryColor = primaryColor,
                            secondaryColor = secondaryColor,
                            innerColor = innerColor,
                            backgroundColor = backgroundColor,
                            cache = activeCache,
                        )

                        is ClickDescription -> drawClickIndicator(
                            description = subDesc,
                            scale = if (animate && childProgress(simultaneousTime.value, subDesc.startOffsetMs, subDesc.pressDurationMs) != null) 0.75f else 1f,
                            outerRadiusPx = outerRadiusPx,
                            innerRadiusPx = innerRadiusPx,
                            thicknessPx = thicknessPx,
                            primaryColor = primaryColor,
                            innerColor = innerColor,
                            backgroundColor = backgroundColor,
                            cache = activeCache,
                        )

                        else -> Unit
                    }
                }
            }

            is PauseDescription -> drawPauseIndicator(
                rotationDegrees = if (animate) pauseRotation.value else 0f,
                outerRadiusPx = outerRadiusPx,
                thicknessPx = thicknessPx,
                primaryColor = primaryColor,
                innerColor = innerColor,
                backgroundColor = backgroundColor,
                cache = activeCache,
            )

            is ImageConditionDescription -> drawImageConditionIndicator(
                description = description,
                displayConfig = displayConfig,
                thicknessPx = thicknessPx,
                cornerRadiusPx = cornerRadiusPx,
                primaryColor = primaryColor,
                backgroundColor = backgroundColor,
                cache = activeCache,
            )

            is ColorConditionDescription -> drawColorConditionIndicator(
                description = description,
                primaryColor = primaryColor,
            )

            is TextConditionDescription -> drawTextConditionIndicator(
                description = description,
                thicknessPx = thicknessPx,
                cornerRadiusPx = cornerRadiusPx,
                primaryColor = primaryColor,
                backgroundColor = backgroundColor,
                cache = activeCache,
            )

            is DefaultDescription -> drawDefaultIndicator(
                description = description,
                outerRadiusPx = outerRadiusPx,
                backgroundColor = backgroundColor,
                cache = activeCache,
            )

            null -> Unit
        }
    }
}

/** Compose durations use Int milliseconds, while action durations use Long milliseconds. */
internal fun SplitDescription.animationEndMs(): Long =
    subDescriptions.mapNotNull { child ->
        when (child) {
            is SwipeDescription -> combinedStrokeEndTime(child.swipeDurationMs, child.startOffsetMs)
            is ClickDescription -> combinedStrokeEndTime(child.pressDurationMs, child.startOffsetMs)
            else -> null
        }
    }.maxOrNull() ?: 0L

internal fun Long.toPreviewAnimationDuration(minimumMillis: Int): Int =
    coerceIn(minimumMillis.toLong(), Int.MAX_VALUE.toLong()).toInt()
